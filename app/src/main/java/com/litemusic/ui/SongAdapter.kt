package com.litemusic.ui

import android.content.res.ColorStateList
import android.view.GestureDetector
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.core.widget.ImageViewCompat
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.color.MaterialColors
import com.litemusic.Api
import com.litemusic.ImageLoader
import com.litemusic.Prefs
import com.litemusic.R
import com.litemusic.Song
import com.litemusic.player.PlayerWidget
import java.util.Locale

/** 通用歌曲列表适配器（搜索/歌单/收藏/缓存列表共用） */
class SongAdapter(
    private val songs: List<Song>,
    private val showLike: Boolean = true,
    /** 传入歌曲 id → 缓存字节数后，行尾显示该歌曲占用的缓存大小 */
    private val sizes: Map<Long, Long> = emptyMap(),
    /** 行尾显示歌曲时长（与缓存大小互斥，用于「我喜欢的音乐」等不显示红心的列表） */
    private val showDuration: Boolean = false,
    /** 长按缓存大小（即右侧尺寸文字）时回调，用于精准删除该歌曲缓存 */
    private val onSizeLongClick: ((Song) -> Unit)? = null,
    /** 长按整行时回调；为空时不挂长按手势 */
    private val onItemLongClick: ((Song) -> Unit)? = null,
    private val onClick: (Int) -> Unit,
) : RecyclerView.Adapter<SongAdapter.VH>() {

    class VH(v: View) : RecyclerView.ViewHolder(v) {
        val cover: ImageView = v.findViewById(R.id.cover)
        val name: TextView = v.findViewById(R.id.name)
        val artist: TextView = v.findViewById(R.id.artist)
        val size: TextView = v.findViewById(R.id.size)
        val like: ImageButton = v.findViewById(R.id.btn_like)
        val albumColumn: TextView? = v.findViewById(R.id.album_column)

        var onSingleTap: (() -> Unit)? = null
        /** 参数为 true 表示双击落在横屏专辑列上 */
        var onDoubleTap: ((Boolean) -> Unit)? = null

        /** 拖动/长按删除由整行统一处理，专辑列不再单独拦截触摸 */
        val detector = GestureDetector(v.context, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean = true

            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                onSingleTap?.invoke()
                return true
            }

            override fun onDoubleTap(e: MotionEvent): Boolean {
                val col = albumColumn
                onDoubleTap?.invoke(col != null && col.visibility == View.VISIBLE && e.x >= col.left)
                return true
            }
        })
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        return VH(LayoutInflater.from(parent.context).inflate(R.layout.item_song, parent, false))
    }

    override fun getItemCount(): Int = songs.size

    override fun onBindViewHolder(h: VH, position: Int) {
        val song = songs[position]
        h.itemView.tag = song.id
        h.name.text = song.name
        // 横屏布局有独立专辑列：歌手留在歌名下方，专辑放入右列；竖屏仍合并为一行
        val albumColumn = h.albumColumn
        if (albumColumn != null) {
            h.artist.text = song.artists
            if (song.album.isEmpty()) {
                albumColumn.visibility = View.GONE
            } else {
                albumColumn.visibility = View.VISIBLE
                albumColumn.text = song.album
            }
            // 专辑列不消费触摸：单击播放、双击打开专辑、长按删除都交给整行手势
            albumColumn.setOnClickListener(null)
            albumColumn.setOnTouchListener(null)
            albumColumn.setOnLongClickListener(null)
            // setOnClickListener(null) 仍会把控件置为可点击，必须显式还原，否则专辑区域会吞掉触摸
            albumColumn.isClickable = false
            albumColumn.isLongClickable = false
        } else {
            h.artist.text = "${song.artists} - ${song.album}"
        }
        ImageLoader.load(h.cover, song.cover, 120)
        // 缓存列表：行尾显示该歌曲占用的体积；长按整行可删除缓存
        val bytes = sizes[song.id] ?: 0L
        if (bytes > 0) {
            h.size.visibility = View.VISIBLE
            h.size.text = formatSize(bytes)
        } else if (showDuration) {
            // 「我喜欢的音乐」：右侧显示时长，替代红心避免与删除手势冲突
            h.size.visibility = View.VISIBLE
            h.size.text = formatDuration(song.duration)
        } else {
            h.size.visibility = View.GONE
        }
        h.size.setOnTouchListener(null)
        h.size.setOnLongClickListener(null)
        h.size.isClickable = false
        h.size.isLongClickable = false

        h.onSingleTap = {
            val p = h.bindingAdapterPosition
            if (p != RecyclerView.NO_POSITION) onClick(p)
        }
        h.onDoubleTap = { albumArea ->
            val ctx = h.itemView.context
            if (albumArea) {
                if (song.albumId > 0) {
                    ctx.startActivity(PlaylistActivity.album(ctx, song.albumId, song.album))
                }
            } else {
                ArtistActivity.openFromSong(ctx, song)
            }
        }
        // 单击 / 双击 / 长按三者互不干扰：单击播放，双击看歌手或专辑，长按交给删除手势
        val remove: ((Song) -> Unit)? = onItemLongClick ?: onSizeLongClick
        if (remove != null) {
            val hintRes = if (onItemLongClick != null) {
                R.string.long_press_remove_song
            } else {
                R.string.long_press_remove_cache
            }
            LongPressDelete.attach(
                h.itemView,
                h.itemView.context.getString(hintRes, song.name),
            ) { remove(song) }
        } else {
            h.itemView.setOnLongClickListener(null)
        }
        // 统一整行手势；长按删除的进度在抬手时取消
        h.itemView.setOnClickListener { }
        h.itemView.setOnTouchListener { _, e ->
            h.detector.onTouchEvent(e)
            if (e.actionMasked == MotionEvent.ACTION_UP ||
                e.actionMasked == MotionEvent.ACTION_CANCEL
            ) {
                LongPressDelete.cancel()
            }
            false
        }
        h.like.visibility = if (showLike) View.VISIBLE else View.GONE
        if (!showLike) return
        h.like.setImageResource(
            if (LikedStore.contains(song.id)) R.drawable.ic_heart_filled else R.drawable.ic_heart
        )
        // 统一红心颜色：未收藏空心、已收藏实心，均为 onSurfaceVariant 灰色
        val heartTint = ColorStateList.valueOf(
            MaterialColors.getColor(
                h.like, com.google.android.material.R.attr.colorOnSurfaceVariant
            )
        )
        ImageViewCompat.setImageTintList(h.like, heartTint)
        h.like.setOnClickListener {
            if (!Prefs.loggedIn) {
                Toast.makeText(h.itemView.context, R.string.not_logged_in, Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            // 以最新收藏状态取反：连续点击时不能沿用 bind 时的旧快照
            val now = !LikedStore.contains(song.id)
            Api.like(song.id, now) { r ->
                if (r.isSuccess) {
                    LikedStore.setLiked(song.id, now)
                    // 同步桌面小组件的红心状态
                    PlayerWidget.update(h.itemView.context)
                    // ViewHolder 可能已被复用，仅当仍绑定这首歌时才更新图标
                    if (h.itemView.tag == song.id) {
                        h.like.setImageResource(if (now) R.drawable.ic_heart_filled else R.drawable.ic_heart)
                        ImageViewCompat.setImageTintList(h.like, heartTint)
                    }
                    Toast.makeText(h.itemView.context,
                        if (now) R.string.favorited else R.string.unfavorited, Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(h.itemView.context, r.exceptionOrNull()?.message, Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    companion object {
        /** 缓存体积：KB / MB / GB 自适应 */
        fun formatSize(bytes: Long): String {
            val kb = bytes / 1024.0
            return when {
                kb >= 1024 * 1024 -> String.format(Locale.US, "%.1f GB", kb / 1024 / 1024)
                kb >= 1024 -> String.format(Locale.US, "%.1f MB", kb / 1024)
                else -> String.format(Locale.US, "%.0f KB", kb)
            }
        }

        /** 歌曲时长：mm:ss */
        fun formatDuration(ms: Long): String {
            val total = ms / 1000
            return String.format(Locale.US, "%02d:%02d", total / 60, total % 60)
        }
    }
}
