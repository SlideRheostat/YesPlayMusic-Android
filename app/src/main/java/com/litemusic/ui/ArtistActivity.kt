package com.litemusic.ui

import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.appbar.AppBarLayout
import com.google.android.material.button.MaterialButton
import com.google.android.material.color.MaterialColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import com.litemusic.Api
import com.litemusic.ImageLoader
import com.litemusic.Playlist
import com.litemusic.Prefs
import com.litemusic.R
import com.litemusic.Song
import com.litemusic.player.PlayerService
import com.litemusic.player.PlayerWidget

/**
 * 歌手主页。
 *
 * 竖屏：顶栏展示艺人信息，下方用「音乐库式」分类按钮切换热门歌曲（12 首）/ 所有专辑 / EP 和单曲。
 * 横屏：顶栏固定，大头像与统计信息随页面滚动收起，头像缩小并滑入返回键所在的一行。
 */
class ArtistActivity : AppCompatActivity() {

    companion object {
        private const val EXTRA_ID = "id"
        private const val EXTRA_NAME = "name"

        fun launch(ctx: Context, id: Long, name: String): Intent =
            Intent(ctx, ArtistActivity::class.java)
                .putExtra(EXTRA_ID, id).putExtra(EXTRA_NAME, name)

        /** 歌曲 → 歌手主页：单歌手直达，多歌手弹出选择 */
        fun openFromSong(ctx: Context, song: Song) {
            val list = song.artistList.filter { it.first > 0 && it.second.isNotEmpty() }
            if (list.isEmpty()) return
            if (list.size == 1) {
                ctx.startActivity(launch(ctx, list[0].first, list[0].second))
                return
            }
            MaterialAlertDialogBuilder(ctx)
                .setTitle(R.string.choose_artist)
                .setItems(list.map { it.second }.toTypedArray()) { _, i ->
                    ctx.startActivity(launch(ctx, list[i].first, list[i].second))
                }
                .show()
        }

        private const val SECTION_SONGS = 0
        private const val SECTION_ALBUMS = 1
        private const val SECTION_EPS = 2

        private const val TYPE_SECTION = 0
        private const val TYPE_SONG = 1
        private const val TYPE_ALBUM = 2
        private const val TYPE_HINT = 3

        /** 热门歌曲展示上限（与网页端默认一致）；横屏固定 4 列，12 首正好 3 行 */
        private const val HOT_SONG_LIMIT = 12
        private const val SONG_COLUMNS = 4
    }

    private lateinit var recycler: RecyclerView
    private lateinit var loading: LoadingBar
    private var followBtnTop: MaterialButton? = null
    private var followBtnBig: MaterialButton? = null
    private var followBtnSmall: MaterialButton? = null
    private var artistAvatar: ImageView? = null
    private var artistInfo: View? = null
    private var artistNameBig: TextView? = null
    private var artistNameSmall: TextView? = null
    private var artistStatsSmall: TextView? = null
    private var artistStatsBig: TextView? = null
    private var btnPlayBig: MaterialButton? = null

    private var artistId = 0L
    private var passedName = ""
    private var followed = false
    private var followBusy = false

    private var songs: List<Song> = emptyList()
    private var allAlbums: List<Playlist> = emptyList()
    private var albums: List<Playlist> = emptyList()
    private var eps: List<Playlist> = emptyList()
    private var artist: Playlist? = null

    private var songsLoaded = false
    private var albumsLoaded = false
    private var portraitSection = SECTION_SONGS

    private var rows: List<ArtistRow> = emptyList()
    private var gridLayoutManager: GridLayoutManager? = null
    private var mini: MiniPlayerController? = null

    // 横屏头部收起动画的测量结果
    private var morphMeasured = false
    private var avatarExpandedX = 0f
    private var avatarExpandedY = 0f
    private var avatarTargetX = 0f
    private var avatarTargetY = 0f

    private val isLandscape: Boolean
        get() = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_artist)

        artistId = intent.getLongExtra(EXTRA_ID, 0)
        passedName = intent.getStringExtra(EXTRA_NAME) ?: ""
        findViewById<TextView>(R.id.artist_name)?.text = passedName
        findViewById<ImageButton>(R.id.btn_back)?.setOnClickListener { finish() }
        followBtnTop = findViewById<MaterialButton>(R.id.btn_follow)?.apply {
            setOnClickListener { toggleFollow() }
        }

        recycler = findViewById(R.id.recycler)
        loading = findViewById(R.id.progress)

        if (isLandscape) {
            val widthDp = resources.displayMetrics.widthPixels / resources.displayMetrics.density
            // 专辑/EP 与首页歌单保持同一列数；歌曲固定 4 列（12 首 = 3 行 4 列）。
            // GridLayoutManager 只有一个 spanCount，这里取两者最小公倍数作为总跨度，
            // 再按条目类型分配跨度，从而在同一列表里实现两种列数。
            val albumColumns = (widthDp / 180).toInt().coerceAtLeast(2)
            val totalSpans = lcm(SONG_COLUMNS, albumColumns)
            gridLayoutManager = GridLayoutManager(this, totalSpans).apply {
                spanSizeLookup = object : GridLayoutManager.SpanSizeLookup() {
                    override fun getSpanSize(position: Int): Int {
                        val row = rows.getOrNull(position) ?: return totalSpans
                        return when (row) {
                            is ArtistRow.SongRow -> totalSpans / SONG_COLUMNS
                            is ArtistRow.AlbumRow -> totalSpans / albumColumns
                            else -> totalSpans
                        }
                    }
                }
            }
            recycler.layoutManager = gridLayoutManager

            artistAvatar = findViewById(R.id.artist_avatar)
            artistInfo = findViewById(R.id.artist_info)
            artistNameBig = findViewById(R.id.artist_name_big)
            artistNameSmall = findViewById(R.id.artist_name_small)
            artistStatsSmall = findViewById(R.id.artist_stats_small)
            artistStatsBig = findViewById(R.id.artist_stats_big)
            btnPlayBig = findViewById(R.id.btn_play_artist)
            followBtnBig = findViewById<MaterialButton>(R.id.btn_follow_big)?.apply {
                setOnClickListener { toggleFollow() }
            }
            followBtnSmall = findViewById<MaterialButton>(R.id.btn_follow_small)?.apply {
                setOnClickListener { toggleFollow() }
            }
            btnPlayBig?.setOnClickListener {
                if (songs.isNotEmpty()) PlayerService.play(this, songs, 0)
            }
            artistNameBig?.text = passedName
            artistNameSmall?.text = passedName
            setupHeaderMorph()
        } else {
            recycler.layoutManager = LinearLayoutManager(this)
            findViewById<MaterialButton>(R.id.btn_artist_section)?.setOnClickListener {
                showSectionDialog()
            }
            updateSectionButton()
        }
        recycler.adapter = ArtistAdapter()
        loading.show()

        mini = MiniPlayerController(this, findViewById(android.R.id.content))
        load()
    }

    private fun load() {
        Api.artistTopSongs(artistId) { r ->
            if (isFinishing) return@artistTopSongs
            songsLoaded = true
            r.onSuccess {
                songs = it.take(HOT_SONG_LIMIT)
                rebuild()
            }.onFailure { if (!albumsLoaded) showError(it.message) }
            checkDone()
        }
        Api.artistAlbums(artistId) { r ->
            if (isFinishing) return@artistAlbums
            albumsLoaded = true
            r.onSuccess { (info, list) ->
                artist = info
                allAlbums = list
                splitAlbums(list)
                rebuild()
            }.onFailure { if (!songsLoaded) showError(it.message) }
            checkDone()
        }
        // 关注态单独走 v1/artist/{id}（artist.followed 为登录态真实值）
        Api.artistFollowed(artistId) { r ->
            if (isFinishing) return@artistFollowed
            followed = r.getOrNull() ?: false
            updateFollowBtn()
        }
    }

    /** 专辑按接口 type 拆分：EP/Single/EP/Single 归入「EP 和单曲」 */
    private fun splitAlbums(list: List<Playlist>) {
        val typed = list.any { it.albumType.isNotEmpty() }
        if (typed) {
            eps = list.filter { isEp(it) }
            albums = list.filterNot { isEp(it) }
        } else {
            // 接口未下发类型时按曲目数兜底：3 首以内视为 EP/单曲
            eps = list.filter { it.trackCount in 1..3 }
            albums = list.filterNot { it.trackCount in 1..3 }
        }
    }

    private fun isEp(p: Playlist): Boolean =
        p.albumType == "EP/Single" || p.albumType == "EP" || p.albumType == "Single"

    private fun albumCountOf(a: Playlist?): Int = when {
        (a?.albumCount ?: 0) > 0 -> a!!.albumCount
        allAlbums.isNotEmpty() -> allAlbums.size
        else -> 0
    }

    /** 把已加载的数据同步到顶栏与横屏头部 */
    private fun bindArtistHeader() {
        val a = artist
        if (!isLandscape) {
            val name = a?.name?.ifEmpty { passedName } ?: passedName
            findViewById<TextView>(R.id.artist_name)?.text = name
            findViewById<TextView>(R.id.artist_sub)?.text = getString(
                R.string.artist_stats,
                a?.trackCount ?: 0,
                albumCountOf(a),
            )
            val cover = a?.cover
            if (!cover.isNullOrEmpty()) {
                ImageLoader.load(findViewById(R.id.artist_pic), cover, 120)
            }
            updateFollowBtn()
            return
        }
        val name = a?.name?.ifEmpty { passedName } ?: passedName
        artistNameBig?.text = name
        artistNameSmall?.text = name
        artistStatsBig?.text = getString(
            R.string.artist_stats,
            a?.trackCount ?: 0,
            albumCountOf(a),
        )
        artistStatsSmall?.text = getString(
            R.string.artist_stats,
            a?.trackCount ?: 0,
            albumCountOf(a),
        )
        val cover = a?.cover
        artistAvatar?.let {
            if (cover.isNullOrEmpty()) it.setImageResource(R.drawable.ic_person)
            else ImageLoader.load(it, cover, 600)
        }
        val canPlay = songs.isNotEmpty()
        btnPlayBig?.isEnabled = canPlay
        btnPlayBig?.alpha = if (canPlay) 1f else 0.45f
        updateFollowBtn()
    }

    private fun updateSectionButton() {
        findViewById<MaterialButton>(R.id.btn_artist_section)?.text = when (portraitSection) {
            SECTION_ALBUMS -> getString(R.string.all_albums)
            SECTION_EPS -> getString(R.string.eps_and_singles)
            else -> getString(R.string.hot_songs)
        }
    }

    private fun showSectionDialog() {
        val labels = arrayOf(
            getString(R.string.hot_songs),
            getString(R.string.all_albums),
            getString(R.string.eps_and_singles),
        )
        val checked = when (portraitSection) {
            SECTION_ALBUMS -> 1
            SECTION_EPS -> 2
            else -> 0
        }
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.choose_category)
            .setSingleChoiceItems(labels, checked) { d, which ->
                d.dismiss()
                portraitSection = when (which) {
                    1 -> SECTION_ALBUMS
                    2 -> SECTION_EPS
                    else -> SECTION_SONGS
                }
                updateSectionButton()
                rebuild()
                recycler.scrollToPosition(0)
            }
            .show()
        ThemeAccent.applyDialog(dialog, this)
    }

    private fun rebuild() {
        if (isFinishing) return
        bindArtistHeader()
        rows = if (isLandscape) buildLandscapeRows() else buildPortraitRows()
        gridLayoutManager?.spanSizeLookup?.invalidateSpanIndexCache()
        recycler.adapter?.notifyDataSetChanged()
    }

    private fun buildPortraitRows(): List<ArtistRow> {
        val out = ArrayList<ArtistRow>()
        when (portraitSection) {
            SECTION_ALBUMS -> albums.forEach { out.add(ArtistRow.AlbumRow(it)) }
            SECTION_EPS -> eps.forEach { out.add(ArtistRow.AlbumRow(it)) }
            else -> songs.forEachIndexed { i, s -> out.add(ArtistRow.SongRow(s, i)) }
        }
        if (out.isEmpty() && songsLoaded && albumsLoaded) {
            out.add(ArtistRow.Hint(getString(R.string.artist_empty)))
        }
        return out
    }

    private fun buildLandscapeRows(): List<ArtistRow> {
        val out = ArrayList<ArtistRow>()
        if (songs.isNotEmpty()) {
            out.add(ArtistRow.Section(getString(R.string.hot_songs), songs.size))
            songs.forEachIndexed { i, s -> out.add(ArtistRow.SongRow(s, i)) }
        }
        if (albums.isNotEmpty()) {
            out.add(ArtistRow.Section(getString(R.string.all_albums), albums.size))
            albums.forEach { out.add(ArtistRow.AlbumRow(it)) }
        }
        if (eps.isNotEmpty()) {
            out.add(ArtistRow.Section(getString(R.string.eps_and_singles), eps.size))
            eps.forEach { out.add(ArtistRow.AlbumRow(it)) }
        }
        if (out.isEmpty() && songsLoaded && albumsLoaded) {
            out.add(ArtistRow.Hint(getString(R.string.artist_empty)))
        }
        return out
    }

    private fun checkDone() {
        if (songsLoaded && albumsLoaded) loading.hide()
    }

    private fun showError(msg: String?) {
        Snackbar.make(recycler, msg ?: getString(R.string.error_network), Snackbar.LENGTH_LONG).show()
    }

    // ---------- 横屏头部收起动画 ----------

    private fun setupHeaderMorph() {
        val appBar = findViewById<AppBarLayout>(R.id.artist_app_bar) ?: return
        appBar.addOnOffsetChangedListener { layout, offset ->
            val range = layout.totalScrollRange
            if (range <= 0) return@addOnOffsetChangedListener
            applyHeaderMorph(offset, range)
        }
    }

    /**
     * 滚动进度 t=0 展开、t=1 完全收起。
     * 头像覆盖层始终位于根布局，按进度缩小并平移到顶栏槽位；
     * 头部信息快速淡出，顶栏的名称/统计/关注在后半程淡入并轻微右移归位。
     */
    private fun applyHeaderMorph(offset: Int, range: Int) {
        val avatar = artistAvatar ?: return
        if (avatar.width <= 0) return
        if (!morphMeasured) {
            val slot = findViewById<View>(R.id.avatar_slot) ?: return
            val parent = avatar.parent as? View ?: return
            val sLoc = IntArray(2)
            val pLoc = IntArray(2)
            slot.getLocationOnScreen(sLoc)
            parent.getLocationOnScreen(pLoc)
            avatarTargetX = sLoc[0] + slot.width / 2f - pLoc[0]
            avatarTargetY = sLoc[1] + slot.height / 2f - pLoc[1]
            avatarExpandedX = avatar.x + avatar.width / 2f
            avatarExpandedY = avatar.y + avatar.height / 2f
            morphMeasured = true
        }
        val t = (-offset.toFloat() / range).coerceIn(0f, 1f)
        val targetScale = dp(32).toFloat() / avatar.width.coerceAtLeast(1)
        val scale = 1f + (targetScale - 1f) * t
        avatar.scaleX = scale
        avatar.scaleY = scale
        avatar.translationX = (avatarTargetX - avatarExpandedX) * t
        avatar.translationY = (avatarTargetY - avatarExpandedY) * t

        artistInfo?.alpha = (1f - t * 2.6f).coerceIn(0f, 1f)
        // 信息区淡出后不再响应点击，避免点到透明按钮
        val infoClickable = t < 0.3f
        btnPlayBig?.isClickable = infoClickable
        followBtnBig?.isClickable = infoClickable
        val small = ((t - 0.35f) / 0.65f).coerceIn(0f, 1f)
        val slide = (1f - small) * dp(12)
        artistNameSmall?.apply {
            alpha = small
            translationX = slide
        }
        artistStatsSmall?.apply {
            alpha = small
            translationX = slide
        }
        followBtnSmall?.apply {
            alpha = small
            translationX = slide
            // 完全收起前不响应点击，避免点到透明按钮
            isClickable = small > 0.4f
        }
    }

    // ---------- 关注 ----------

    private fun toggleFollow() {
        if (!Prefs.loggedIn) {
            Toast.makeText(this, R.string.not_logged_in, Toast.LENGTH_SHORT).show()
            return
        }
        if (followBusy) return
        followBusy = true
        followBtnTop?.isEnabled = false
        followBtnBig?.isEnabled = false
        followBtnSmall?.isEnabled = false
        val target = !followed
        Api.artistSub(artistId, target) { r ->
            if (isFinishing) return@artistSub
            followBusy = false
            if (r.isSuccess) {
                followed = target
            } else {
                Toast.makeText(
                    this,
                    r.exceptionOrNull()?.message ?: getString(R.string.action_failed),
                    Toast.LENGTH_SHORT,
                ).show()
            }
            updateFollowBtn()
        }
    }

    private fun updateFollowBtn() {
        val text = getString(if (followed) R.string.followed else R.string.follow)
        followBtnTop?.apply {
            this.text = text
            isEnabled = true
            visibility = if (isLandscape) View.GONE else View.VISIBLE
            applyFollowStyle(this)
        }
        followBtnBig?.apply {
            this.text = text
            isEnabled = true
            applyFollowStyle(this)
        }
        followBtnSmall?.apply {
            this.text = text
            isEnabled = true
            applyFollowStyle(this)
        }
    }

    /**
     * 统一横竖屏关注按钮状态：
     * 未关注 → 透明底 + 描边（当前横屏空心样式）；已关注 → 主题色实心按钮。
     */
    private fun applyFollowStyle(button: MaterialButton) {
        val accent = ThemeAccent.primary(this)
        val outline = MaterialColors.getColor(
            button, com.google.android.material.R.attr.colorOutline, 0
        )
        if (followed) {
            val onAccent = ThemeAccent.onAccent(accent)
            button.backgroundTintList = ColorStateList.valueOf(accent)
            button.setTextColor(onAccent)
            button.iconTint = ColorStateList.valueOf(onAccent)
            button.strokeWidth = 0
        } else {
            button.backgroundTintList = ColorStateList.valueOf(Color.TRANSPARENT)
            button.setTextColor(accent)
            button.iconTint = ColorStateList.valueOf(accent)
            button.strokeWidth = dp(1)
            button.strokeColor = ColorStateList.valueOf(outline)
        }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun gcd(a: Int, b: Int): Int = if (b == 0) a else gcd(b, a % b)

    private fun lcm(a: Int, b: Int): Int = a / gcd(a, b) * b

    override fun onResume() {
        super.onResume()
        // 全局主题着色在 onResume 之后执行；延迟一帧再套用关注按钮样式，避免被覆盖
        window.decorView.post { updateFollowBtn() }
    }

    override fun onStart() {
        super.onStart()
        mini?.onStart()
    }

    override fun onStop() {
        mini?.onStop()
        super.onStop()
    }

    override fun onDestroy() {
        loading.hide()
        super.onDestroy()
    }

    // ---------- 适配器 ----------

    private inner class ArtistAdapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

        override fun getItemCount(): Int = rows.size

        override fun getItemViewType(position: Int): Int = when (rows[position]) {
            is ArtistRow.Section -> TYPE_SECTION
            is ArtistRow.SongRow -> TYPE_SONG
            is ArtistRow.AlbumRow -> TYPE_ALBUM
            is ArtistRow.Hint -> TYPE_HINT
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val inf = LayoutInflater.from(parent.context)
            return when (viewType) {
                TYPE_SECTION -> LandSectionVH(
                    inf.inflate(R.layout.item_artist_section, parent, false)
                )
                TYPE_SONG -> if (isLandscape) {
                    CompactSongVH(inf.inflate(R.layout.item_song_compact, parent, false))
                } else {
                    SongVH(inf.inflate(R.layout.item_song, parent, false))
                }
                TYPE_ALBUM -> if (isLandscape) {
                    AlbumCardVH(inf.inflate(R.layout.item_playlist, parent, false))
                } else {
                    SongVH(inf.inflate(R.layout.item_song, parent, false))
                }
                else -> HintVH(inf.inflate(R.layout.item_hint, parent, false) as TextView)
            }
        }

        override fun onBindViewHolder(h: RecyclerView.ViewHolder, pos: Int) {
            val row = rows[pos]
            when (row) {
                is ArtistRow.Section -> (h as LandSectionVH).bind(row)
                is ArtistRow.SongRow -> if (h is CompactSongVH) h.bind(row) else (h as SongVH).bindSong(row)
                is ArtistRow.AlbumRow -> if (h is AlbumCardVH) h.bind(row.album) else (h as SongVH).bindAlbum(row.album)
                is ArtistRow.Hint -> (h as HintVH).text.text = row.text
            }
        }
    }

    private inner class LandSectionVH(v: View) : RecyclerView.ViewHolder(v) {
        private val title: TextView = v.findViewById(R.id.section_title)

        fun bind(row: ArtistRow.Section) {
            title.text = row.title
        }
    }

    private inner class CompactSongVH(v: View) : RecyclerView.ViewHolder(v) {
        private val cover: ImageView = v.findViewById(R.id.cover)
        private val name: TextView = v.findViewById(R.id.name)
        private val artist: TextView = v.findViewById(R.id.artist)

        fun bind(row: ArtistRow.SongRow) {
            val song = row.song
            name.text = song.name
            artist.text = song.artists
            ImageLoader.load(cover, song.cover, 120)
            itemView.setOnClickListener {
                if (row.index in songs.indices) {
                    PlayerService.play(this@ArtistActivity, songs, row.index)
                }
            }
            itemView.setOnLongClickListener {
                openFromSong(itemView.context, song)
                true
            }
        }
    }

    private inner class AlbumCardVH(v: View) : RecyclerView.ViewHolder(v) {
        private val cover: ImageView = v.findViewById(R.id.cover)
        private val name: TextView = v.findViewById(R.id.name)
        private val count: TextView = v.findViewById(R.id.count)

        fun bind(album: Playlist) {
            name.text = album.name
            val badge = album.subtitle ?: album.albumType.ifEmpty { "" }
            count.text = badge
            count.visibility = if (badge.isEmpty()) View.GONE else View.VISIBLE
            ImageLoader.load(cover, album.cover, 300)
            itemView.setOnClickListener {
                startActivity(PlaylistActivity.album(this@ArtistActivity, album.id, album.name))
            }
        }
    }

    private inner class SongVH(v: View) : RecyclerView.ViewHolder(v) {
        private val cover: ImageView = v.findViewById(R.id.cover)
        private val name: TextView = v.findViewById(R.id.name)
        private val artist: TextView = v.findViewById(R.id.artist)
        private val like: ImageButton = v.findViewById(R.id.btn_like)

        fun bindSong(row: ArtistRow.SongRow) {
            val song = row.song
            name.text = song.name
            artist.text = "${song.artists} - ${song.album}"
            ImageLoader.load(cover, song.cover, 120)
            like.visibility = View.VISIBLE
            like.tag = song.id
            like.setImageResource(
                if (LikedStore.contains(song.id)) R.drawable.ic_heart_filled else R.drawable.ic_heart
            )
            like.setOnClickListener { toggleLike(song, like) }
            artist.setOnClickListener(null)
            itemView.setOnLongClickListener {
                openFromSong(itemView.context, song)
                true
            }
            itemView.setOnClickListener {
                if (row.index in songs.indices) {
                    PlayerService.play(this@ArtistActivity, songs, row.index)
                }
            }
        }

        fun bindAlbum(album: Playlist) {
            name.text = album.name
            artist.text = listOfNotNull(
                album.subtitle?.takeIf { it.isNotEmpty() },
                getString(R.string.track_count, album.trackCount),
            ).joinToString(" · ")
            ImageLoader.load(cover, album.cover, 120)
            like.visibility = View.GONE
            artist.setOnClickListener(null)
            itemView.setOnLongClickListener(null)
            itemView.setOnClickListener {
                startActivity(PlaylistActivity.album(this@ArtistActivity, album.id, album.name))
            }
        }
    }

    private class HintVH(val text: TextView) : RecyclerView.ViewHolder(text)

    private fun toggleLike(song: Song, btn: ImageButton) {
        if (!Prefs.loggedIn) {
            Toast.makeText(this, R.string.not_logged_in, Toast.LENGTH_SHORT).show()
            return
        }
        val now = !LikedStore.contains(song.id)
        Api.like(song.id, now) { r ->
            if (r.isSuccess) {
                LikedStore.setLiked(song.id, now)
                PlayerWidget.update(this)
                // 行可能已被复用为别的歌，只更新仍绑定这首歌的按钮图标
                if (btn.tag == song.id) {
                    btn.setImageResource(if (now) R.drawable.ic_heart_filled else R.drawable.ic_heart)
                }
            } else {
                Toast.makeText(this, r.exceptionOrNull()?.message, Toast.LENGTH_SHORT).show()
            }
        }
    }
}

/** 艺人页行模型（横屏分区 + 歌曲/专辑条目） */
private sealed class ArtistRow {
    class Section(val title: String, val count: Int) : ArtistRow()
    class SongRow(val song: Song, val index: Int) : ArtistRow()
    class AlbumRow(val album: Playlist) : ArtistRow()
    class Hint(val text: String) : ArtistRow()
}
