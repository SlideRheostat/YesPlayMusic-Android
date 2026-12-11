package com.litemusic.ui

import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.os.Bundle
import android.view.View
import android.widget.ImageButton
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.widget.ImageViewCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import com.google.android.material.color.MaterialColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import com.litemusic.Api
import com.litemusic.Playlist
import com.litemusic.Prefs
import com.litemusic.R
import com.litemusic.Song
import com.litemusic.player.PlayerService
import com.litemusic.player.PlayerWidget

/** 歌单/每日推荐/我喜欢的 通用歌曲列表页 */
class PlaylistActivity : AppCompatActivity() {

    private var songs: List<Song> = emptyList()
    private lateinit var recycler: RecyclerView
    private lateinit var loading: LoadingBar
    private lateinit var titleView: TextView
    private lateinit var subtitleView: TextView
    private lateinit var btnSub: ImageButton
    private lateinit var mini: MiniPlayerController
    private var detail: Playlist? = null
    private var subBusy = false
    private var playlistId = 0L
    /** 页面类型：0 歌单 1 每日推荐 2 我喜欢的 3 专辑 */
    private var type = 0
    /** 是否是我创建的歌单（可移除歌曲） */
    private var editable = false

    companion object {
        private const val EXTRA_TYPE = "type"   // 0 歌单 1 每日推荐 2 我喜欢的 3 专辑
        private const val EXTRA_ID = "id"
        private const val EXTRA_NAME = "name"
        private const val EXTRA_HIDE_SUB = "hideSub"

        fun launch(ctx: Context, id: Long, name: String, hideSub: Boolean = false): Intent {
            return Intent(ctx, PlaylistActivity::class.java)
                .putExtra(EXTRA_TYPE, 0).putExtra(EXTRA_ID, id).putExtra(EXTRA_NAME, name)
                .putExtra(EXTRA_HIDE_SUB, hideSub)
        }

        fun album(ctx: Context, id: Long, name: String): Intent {
            return Intent(ctx, PlaylistActivity::class.java)
                .putExtra(EXTRA_TYPE, 3).putExtra(EXTRA_ID, id).putExtra(EXTRA_NAME, name)
        }

        fun daily(ctx: Context): Intent {
            return Intent(ctx, PlaylistActivity::class.java)
                .putExtra(EXTRA_TYPE, 1).putExtra(EXTRA_NAME, ctx.getString(R.string.daily_recommend))
        }

        fun liked(ctx: Context, id: Long = 0L): Intent {
            return Intent(ctx, PlaylistActivity::class.java)
                .putExtra(EXTRA_TYPE, 2).putExtra(EXTRA_ID, id)
                .putExtra(EXTRA_NAME, ctx.getString(R.string.my_favorites))
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_playlist)

        recycler = findViewById(R.id.recycler)
        loading = findViewById(R.id.progress)
        titleView = findViewById(R.id.title)
        subtitleView = findViewById(R.id.subtitle)

        mini = MiniPlayerController(this, findViewById(android.R.id.content))

        val type = intent.getIntExtra(EXTRA_TYPE, 0)
        this.type = type
        val name = intent.getStringExtra(EXTRA_NAME) ?: ""
        playlistId = intent.getLongExtra(EXTRA_ID, 0)
        titleView.text = name
        recycler.layoutManager = LinearLayoutManager(this)

        findViewById<ImageButton>(R.id.btn_back).setOnClickListener { finish() }
        btnSub = findViewById(R.id.btn_sub)
        btnSub.setOnClickListener { toggleSub() }
        findViewById<MaterialButton>(R.id.btn_play_all).setOnClickListener {
            if (songs.isEmpty()) {
                Toast.makeText(this, R.string.list_empty, Toast.LENGTH_SHORT).show()
            } else {
                PlayerService.play(this, songs, 0)
            }
        }

        loading.show()
        when (type) {
            1 -> Api.recommendSongs { r -> handle(r) }
            2 -> if (playlistId > 0) {
                // 已知“我喜欢的音乐”歌单 id 时直接拉歌单详情，避免 300 首上限
                Api.playlistDetail(playlistId) { r ->
                    r.getOrNull()?.let { (pl, list) ->
                        detail = pl
                        subtitleView.text = getString(R.string.track_count, list.size)
                    }
                    handle(r.map { it.second })
                }
            } else {
                loadLiked()
            }
            3 -> Api.albumDetail(intent.getLongExtra(EXTRA_ID, 0)) { r ->
                handle(r.map { it.second })
                r.getOrNull()?.let { (album, list) ->
                    detail = album
                    updateSubBtn()
                    // 专辑详情接口不一定返回收藏态：再用收藏专辑列表校正一次，
                    // 避免已收藏专辑显示为未收藏、首次点击反而“收藏”导致要点两次
                    syncAlbumSubState(album.id)
                    titleView.text = album.name.ifEmpty { name }
                    subtitleView.text = listOfNotNull(
                        album.subtitle?.takeIf { it.isNotEmpty() },
                        getString(R.string.track_count, list.size),
                    ).joinToString(" · ")
                }
            }
            else -> Api.playlistDetail(intent.getLongExtra(EXTRA_ID, 0)) { r ->
                r.getOrNull()?.let { (pl, list) ->
                    detail = pl
                    // 仅自己创建且未收藏的歌单允许移除歌曲
                    editable = pl.creatorId > 0 && pl.creatorId == Prefs.userId && !pl.subscribed
                    updateSubBtn()
                    subtitleView.text = getString(R.string.track_count, list.size)
                }
                handle(r.map { it.second })
            }
        }
    }

    /** 歌单/专辑页显示收藏按钮（每日推荐、我喜欢的、自建歌单以及指定隐藏的页面不显示） */
    private fun updateSubBtn() {
        if (type != 0 && type != 3) {
            btnSub.visibility = View.GONE
            return
        }
        // 自建歌单不需要“收藏自己的歌单”，隐藏右上角爱心
        if (editable) {
            btnSub.visibility = View.GONE
            return
        }
        if (intent.getBooleanExtra(EXTRA_HIDE_SUB, false)) {
            btnSub.visibility = View.GONE
            return
        }
        btnSub.visibility = View.VISIBLE
        val sub = detail?.subscribed == true
        btnSub.setImageResource(if (sub) R.drawable.ic_heart_filled else R.drawable.ic_heart)
        // 与歌曲列表的红心保持一致：已收藏实心、未收藏空心，统一用 onSurfaceVariant，
        // 深浅色模式都能自动反色保证可读（此前专辑页用白色实心，浅色模式不可见）。
        val tint = MaterialColors.getColor(
            btnSub, com.google.android.material.R.attr.colorOnSurfaceVariant
        )
        ImageViewCompat.setImageTintList(btnSub, ColorStateList.valueOf(tint))
    }

    /** 用“收藏的专辑”列表校正当前专辑的收藏态（专辑详情接口未可靠返回该字段） */
    private fun syncAlbumSubState(id: Long) {
        if (!Prefs.loggedIn) return
        // 校正完成前不接受点击，避免拿到错误初始态时第一次点击变成“收藏”
        subBusy = true
        Api.albumSublist { r ->
            subBusy = false
            if (isFinishing || isDestroyed) return@albumSublist
            val list = r.getOrNull() ?: return@albumSublist
            val sub = list.any { it.id == id }
            val d = detail
            if (d != null && d.id == id && d.subscribed != sub) {
                d.subscribed = sub
                updateSubBtn()
            }
        }
    }

    private fun toggleSub() {
        val d = detail ?: return
        if (!Prefs.loggedIn) {
            Toast.makeText(this, R.string.not_logged_in, Toast.LENGTH_SHORT).show()
            return
        }
        if (subBusy) return
        subBusy = true
        val sub = !d.subscribed
        val cb: (Result<Boolean>) -> Unit = { r ->
            subBusy = false
            if (!isFinishing) {
                if (r.isSuccess) {
                    d.subscribed = sub
                    updateSubBtn()
                    Toast.makeText(this,
                        if (sub) R.string.subscribe_ok else R.string.unsubscribe_ok,
                        Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(this,
                        r.exceptionOrNull()?.message ?: getString(R.string.subscribe_fail),
                        Toast.LENGTH_SHORT).show()
                }
            }
        }
        if (type == 3) Api.albumSub(d.id, sub, cb) else Api.playlistSubscribe(d.id, sub, cb)
    }

    override fun onStart() {
        super.onStart()
        mini.onStart()
    }

    override fun onStop() {
        mini.onStop()
        super.onStop()
    }

    override fun onDestroy() {
        loading.hide()
        super.onDestroy()
    }

    private fun loadLiked() {
        Api.likelist { r ->
            val ids = r.getOrNull()
            if (ids.isNullOrEmpty()) {
                if (r.isFailure) handle(r.map { emptyList<Song>() }) else handle(Result.success(emptyList()))
                return@likelist
            }
            Api.songDetail(ids.take(300)) { r2 -> handle(r2) }
        }
    }

    private fun handle(r: Result<List<Song>>) {
        if (isFinishing) return
        loading.hide()
        r.onSuccess {
            songs = it.filter { s -> s.id > 0 }
            subtitleView.text = if (subtitleView.text.isEmpty()) getString(R.string.track_count, songs.size) else subtitleView.text
            bindAdapter()
        }.onFailure {
            Snackbar.make(recycler, it.message ?: getString(R.string.error_network), Snackbar.LENGTH_LONG).show()
        }
    }

    /** 自建歌单：长按歌曲确认移除；「我喜欢的音乐」右侧显示时长而非红心 */
    private fun bindAdapter() {
        val likedPage = intent.getIntExtra(EXTRA_TYPE, 0) == 2
        recycler.adapter = SongAdapter(
            songs = songs,
            showLike = !likedPage,
            showDuration = likedPage,
            onItemLongClick = when {
                editable -> ({ song: Song ->
                    val pos = songs.indexOfFirst { it.id == song.id }
                    if (pos >= 0) removeSong(pos, song)
                })
                likedPage -> ({ song: Song ->
                    val pos = songs.indexOfFirst { it.id == song.id }
                    if (pos >= 0) removeLikedSong(pos, song)
                })
                else -> null
            },
        ) { index ->
            PlayerService.play(this, songs, index)
        }
    }

    /** 「我喜欢的音乐」：长按删除即取消收藏 */
    private fun removeLikedSong(pos: Int, song: Song) {
        Api.like(song.id, false) { r ->
            if (isFinishing || isDestroyed) return@like
            if (r.isSuccess) {
                LikedStore.setLiked(song.id, false)
                PlayerWidget.update(this)
                val list = songs.toMutableList()
                if (pos in list.indices) list.removeAt(pos)
                songs = list
                bindAdapter()
                subtitleView.text = getString(R.string.track_count, songs.size)
                Toast.makeText(this, R.string.deleted, Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(
                    this,
                    r.exceptionOrNull()?.message ?: getString(R.string.delete_failed),
                    Toast.LENGTH_SHORT,
                ).show()
            }
        }
    }

    private fun removeSong(pos: Int, song: Song) {
        Api.removeSongFromPlaylist(playlistId, song.id) { r ->
            if (isFinishing || isDestroyed) return@removeSongFromPlaylist
            if (r.isSuccess) {
                val list = songs.toMutableList()
                if (pos in list.indices) list.removeAt(pos)
                songs = list
                bindAdapter()
                subtitleView.text = getString(R.string.track_count, songs.size)
                Toast.makeText(this, R.string.deleted, Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(
                    this,
                    r.exceptionOrNull()?.message ?: getString(R.string.delete_failed),
                    Toast.LENGTH_SHORT,
                ).show()
            }
        }
    }
}
