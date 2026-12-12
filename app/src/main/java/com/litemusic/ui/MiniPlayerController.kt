package com.litemusic.ui

import android.app.Activity
import android.content.Intent
import android.content.res.Configuration
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import androidx.core.view.animation.PathInterpolatorCompat
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.litemusic.ImageLoader
import com.litemusic.R
import com.litemusic.Song
import com.litemusic.player.PlayerService
import kotlin.math.ceil

/**
 * 迷你播放条控制器：主页面（底栏上方）与次级页面（屏幕底部）共用。
 * 宿主 Activity 需在 onStart/onStop 调用 onStart()/onStop()。
 */
class MiniPlayerController(activity: Activity, root: View) : PlayerService.Listener {

    private val card: MaterialCardView = root.findViewById(R.id.mini_player)
    private val content: LinearLayout = root.findViewById(R.id.mini_content)
    private val textColumn: LinearLayout = root.findViewById(R.id.mini_text)
    private val cover: ImageView = root.findViewById(R.id.mini_cover)
    private val title: TextView = root.findViewById(R.id.mini_title)
    private val artist: TextView = root.findViewById(R.id.mini_artist)
    private val play: MaterialButton = root.findViewById(R.id.mini_play)
    private val prev: MaterialButton = root.findViewById(R.id.mini_prev)
    private val next: MaterialButton = root.findViewById(R.id.mini_next)
    private val progressRing: MiniProgressRing = root.findViewById(R.id.mini_progress)

    private val decelerate = PathInterpolatorCompat.create(0.05f, 0.7f, 0.1f, 1f)
    /** 已显示的播放态，避免重复设置图标 */
    private var shownPlaying: Boolean? = null
    /** 横屏时卡片按内容收窄，文本列宽度需要按歌名精确计算；竖屏保持整行宽度 */
    private var landscape = false

    init {
        landscape = card.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        if (landscape) adaptForLandscape()
        setupArtistMarquee()
        card.setOnClickListener {
            activity.startActivity(Intent(activity, PlayerActivity::class.java))
        }
        play.setOnClickListener { PlayerService.instance?.togglePlay() }
        prev.setOnClickListener { PlayerService.instance?.prev() }
        next.setOnClickListener { PlayerService.instance?.next() }
    }

    /**
     * 横屏：迷你播放条按内容收窄并贴右下角；竖屏保持原有的整行宽度与位置。
     *
     * 文本列宽度由歌名的实际渲染宽度决定，卡片"恰好"容纳完整歌名（不再出现省略号）；
     * 歌手名长度超出该宽度时由跑马灯滚动展示。
     */
    private fun adaptForLandscape() {
        (card.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
            lp.width = FrameLayout.LayoutParams.WRAP_CONTENT
            lp.gravity = Gravity.END or Gravity.BOTTOM
            card.layoutParams = lp
        }
        // mini_content 的父容器是 MaterialCardView（FrameLayout 系），这里必须用
        // FrameLayout.LayoutParams；此前按 LinearLayout.LayoutParams 取会恒为 null，设置不生效。
        (content.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
            lp.width = FrameLayout.LayoutParams.WRAP_CONTENT
            content.layoutParams = lp
        }
        (textColumn.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
            lp.width = LinearLayout.LayoutParams.WRAP_CONTENT
            lp.weight = 0f
            textColumn.layoutParams = lp
        }
        // 歌名只显示一行且不使用省略号：宽度按文字精确计算，只有超出可用空间时才滚动
        title.setSingleLine(true)
        title.ellipsize = null
        val parent = card.parent as? View
        parent?.addOnLayoutChangeListener { _, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
            if (right - left != oldRight - oldLeft || bottom - top != oldBottom - oldTop) {
                updateTextWidth(parent)
            }
        }
        card.post { updateTextWidth() }
    }

    /** 歌手名固定为跑马灯（单行 + 无限次滚动）：文本不超出宽度时静止不动 */
    private fun setupArtistMarquee() {
        artist.setSingleLine(true)
        artist.ellipsize = TextUtils.TruncateAt.MARQUEE
        artist.marqueeRepeatLimit = -1
        artist.isSelected = true
    }

    /**
     * 按歌名的实际像素宽度直接确定卡片宽度，让卡片"恰好"容纳完整歌名：
     * 卡片宽 = 固定部分（封面/按钮/内边距）+ 歌名宽度，父容器放不下时才收缩；
     * 此时歌名与歌手都降级为跑马灯，不做省略号截断。
     */
    private fun updateTextWidth(parent: View? = card.parent as? View) {
        val p = parent ?: return
        if (p.width <= 0) return
        val lp = card.layoutParams as? FrameLayout.LayoutParams ?: return
        val fixed = fixedWidth()
        val maxCardWidth = (p.width - p.paddingLeft - p.paddingRight -
            lp.marginStart - lp.marginEnd).coerceAtLeast(fixed + 1)
        val titleWidth = titleTextWidth()
        val cardWidth = (fixed + titleWidth).coerceAtMost(maxCardWidth)
        val column = (cardWidth - fixed).coerceAtLeast(0)
        if (lp.width != cardWidth) {
            lp.width = cardWidth
            card.layoutParams = lp
        }
        (textColumn.layoutParams as? LinearLayout.LayoutParams)?.let {
            if (it.width != column) {
                it.width = column
                it.weight = 0f
                textColumn.layoutParams = it
            }
        }
        title.maxWidth = column
        artist.maxWidth = column
        // 歌名宽度已按文字精确计算，只有父容器放不下时才改为滚动
        setMarquee(title, titleWidth > column)
    }

    /**
     * 卡片中除文本列以外的固定宽度：优先使用实际测量值（字体缩放/按钮最小宽度等
     * 与 dp 估算不一致时以真实布局为准），未完成布局时退回 dp 常量。
     */
    private fun fixedWidth(): Int {
        val textLp = textColumn.layoutParams as? ViewGroup.MarginLayoutParams
        if (content.width > 0) {
            var sum = content.paddingLeft + content.paddingRight
            var measured = false
            for (i in 0 until content.childCount) {
                val child = content.getChildAt(i)
                if (child === textColumn) continue
                if (child.width > 0) measured = true
                val mlp = child.layoutParams as? ViewGroup.MarginLayoutParams
                sum += child.width + (mlp?.marginStart ?: 0) + (mlp?.marginEnd ?: 0)
            }
            // 文本列左边距也是固定开销
            sum += textLp?.marginStart ?: 0
            if (measured) return sum
        }
        val density = card.resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()
        // 12(内容起始内边距) + 48(封面) + 12(封面右边距) + 48(上一首) + 60(播放键圈) + 48(下一首) + 4(内容末尾内边距)
        return dp(12) + dp(48) + dp(12) + dp(48) + dp(60) + dp(48) + dp(4)
    }

    /** 歌名渲染成一行所需的像素宽度（含内边距，+1 抵消测量取整误差） */
    private fun titleTextWidth(): Int {
        val text = title.text?.toString().orEmpty()
        return ceil(title.paint.measureText(text)).toInt() +
            title.paddingLeft + title.paddingRight + 1
    }

    private fun setMarquee(tv: TextView, enabled: Boolean) {
        val target = if (enabled) TextUtils.TruncateAt.MARQUEE else null
        if (tv.ellipsize != target) tv.ellipsize = target
        tv.marqueeRepeatLimit = if (enabled) -1 else 0
        if (enabled && !tv.isSelected) tv.isSelected = true
    }

    /** 切歌后让歌手名的跑马灯从起点重新滚动 */
    private fun restartArtistMarquee() {
        artist.isSelected = false
        artist.isSelected = true
    }

    fun onStart() {
        PlayerService.addListener(this)
        sync()
    }

    fun onStop() {
        PlayerService.removeListener(this)
    }

    private fun sync() {
        val s = PlayerService.instance
        val song = s?.currentSong
        if (song == null) {
            // 无歌时同时重置图标态，避免下次显示同一状态时不刷新
            shownPlaying = null
            card.visibility = View.GONE
            return
        }
        if (card.visibility != View.VISIBLE) {
            card.visibility = View.VISIBLE
            // M3 emphasized decelerate：向上浮入
            card.animate().cancel()
            card.alpha = 0f
            card.translationY = 24f * card.resources.displayMetrics.density
            card.animate()
                .alpha(1f)
                .translationY(0f)
                .setDuration(250)
                .setInterpolator(decelerate)
                .start()
        }
        title.text = song.name
        artist.text = song.artists
        // 横屏：文本列宽度跟着歌名重算，保证完整显示；歌手名跑马灯从头滚动
        if (landscape) updateTextWidth()
        restartArtistMarquee()
        ImageLoader.load(cover, song.cover, 120)
        applyPlayIcon(s.playing)
        // 切歌/回到前台/拖动进度后同步真实进度（不补间，立即落在正确位置）
        progressRing.setProgress(
            if (s.duration > 0) s.position.toFloat() / s.duration else 0f,
            animated = false,
        )
    }

    private fun applyPlayIcon(playing: Boolean) {
        if (shownPlaying == playing) return
        shownPlaying = playing
        play.setIconResource(if (playing) R.drawable.ic_pause else R.drawable.ic_play)
    }

    override fun onSongChanged(song: Song?) {
        (card.context as? Activity)?.runOnUiThread { sync() }
    }

    override fun onPlayStateChanged(playing: Boolean) {
        (card.context as? Activity)?.runOnUiThread { sync() }
    }

    /** 进度每 500ms 回调一次；自动起播不一定触发 onPlayStateChanged，这里兜底同步图标与进度环 */
    override fun onProgress(positionMs: Int, durationMs: Int) {
        val s = PlayerService.instance ?: return
        (card.context as? Activity)?.runOnUiThread {
            applyPlayIcon(s.playing)
            progressRing.setProgress(
                if (durationMs > 0) positionMs.toFloat() / durationMs else 0f,
            )
        }
    }
}
