package com.litemusic.ui

import android.animation.ArgbEvaluator
import android.animation.ValueAnimator
import android.content.ContentValues
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.text.InputType
import android.util.LruCache
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.animation.Interpolator
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.view.animation.PathInterpolatorCompat
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.litemusic.Api
import com.litemusic.ImageLoader
import com.litemusic.LyricLine
import com.litemusic.Prefs
import com.litemusic.R
import com.litemusic.Song
import com.litemusic.player.PlayerService
import com.litemusic.player.PlayerWidget

class PlayerActivity : AppCompatActivity(), PlayerService.Listener {

    companion object {
        /** 歌词内存缓存（LRU，最多 50 首；线程安全），旋转屏幕/重进播放页免重复请求 */
        private val lyricCache = object : LruCache<Long, List<LyricLine>>(50) {}

        private const val REQ_WRITE_STORAGE = 21
    }

    private lateinit var cover: ImageView
    private lateinit var lyricScroll: ScrollView
    private lateinit var lyricContainer: LinearLayout
    private lateinit var songName: TextView
    private lateinit var songArtist: TextView
    private lateinit var seek: LinearProgressIndicator
    private lateinit var seekTouch: View
    private lateinit var timeCurrent: TextView
    private lateinit var timeTotal: TextView
    private lateinit var btnPlay: ImageButton
    private lateinit var btnMode: ImageButton
    private lateinit var btnLike: ImageButton
    private lateinit var btnAdd: ImageButton
    private lateinit var btnQueue: ImageButton
    private lateinit var btnTrans: TextView

    private var lyrics: List<LyricLine> = emptyList()
    private val lyricRows = ArrayList<LinearLayout>()
    private var lyricScrollAnim: ValueAnimator? = null
    private var seekAnim: ValueAnimator? = null
    private var lyricShown = false
    private var currentLyricIndex = -1
    private var userSeeking = false
    private var songId: Long = -1
    private var playIconState: Boolean? = null
    private var lyricLoading = false
    private lateinit var lyricEmpty: TextView

    /** 自定义主题色：当前歌词行强调色；其余歌词行使用 onSurface */
    private var accentColor = 0
    private var lyricMainColor = 0
    private var lyricTransColor = 0

    /** 从小组件进入时服务可能已被回收：等待服务拉起的重试次数 */
    private var waitingRestore = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_player)

        accentColor = ThemeAccent.primary(this)
        lyricMainColor = themeColor(com.google.android.material.R.attr.colorOnSurface)
        lyricTransColor = themeColor(com.google.android.material.R.attr.colorOnSurfaceVariant)

        cover = findViewById(R.id.cover)
        lyricScroll = findViewById(R.id.lyric_scroll)
        lyricContainer = findViewById(R.id.lyric_container)
        lyricEmpty = findViewById(R.id.lyric_empty)
        songName = findViewById(R.id.song_name)
        songArtist = findViewById(R.id.song_artist)
        seek = findViewById(R.id.seek)
        seekTouch = findViewById(R.id.seek_touch)
        timeCurrent = findViewById(R.id.time_current)
        timeTotal = findViewById(R.id.time_total)
        btnPlay = findViewById(R.id.btn_play)
        btnMode = findViewById(R.id.btn_mode)
        btnLike = findViewById(R.id.btn_like)
        btnAdd = findViewById(R.id.btn_add_to_playlist)
        btnQueue = findViewById(R.id.btn_queue)
        btnTrans = findViewById(R.id.btn_trans_toggle)

        findViewById<ImageButton>(R.id.btn_back).setOnClickListener { finish() }
        btnPlay.setOnClickListener { PlayerService.instance?.togglePlay() }
        findViewById<ImageButton>(R.id.btn_prev).setOnClickListener { PlayerService.instance?.prev() }
        findViewById<ImageButton>(R.id.btn_next).setOnClickListener { PlayerService.instance?.next() }
        // 点击封面切换歌词界面（仅竖屏）；长按下载封面
        cover.setOnClickListener { if (!isLand) toggleLyric() }
        cover.setOnLongClickListener {
            promptDownloadCover()
            true
        }
        btnTrans.setOnClickListener { onTransClick() }
        updateTransBtn()
        syncLyricVisibility()
        setupLyricArea()
        // 点击歌手名进入歌手主页（多歌手时弹出选择）
        songArtist.setOnClickListener {
            PlayerService.instance?.currentSong?.let { ArtistActivity.openFromSong(this, it) }
        }
        btnMode.setOnClickListener {
            val s = PlayerService.instance ?: return@setOnClickListener
            updateModeIcon(s.cycleMode())
            bounce(btnMode)
        }
        btnLike.setOnClickListener { toggleLike() }
        btnAdd.setOnClickListener { showAddToPlaylist() }
        btnQueue.setOnClickListener { showQueue() }

        // M3 进展指标 + 透明触摸层：拖动时实时预览进度与时间文案，松手后跳转播放位置
        seekTouch.setOnTouchListener { v, e ->
            val max = seek.max.coerceAtLeast(1)
            val frac = (e.x / v.width.coerceAtLeast(1)).coerceIn(0f, 1f)
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                    userSeeking = true
                    seekAnim?.cancel()
                    seek.setProgressCompat((frac * max).toInt(), false)
                    val dur = PlayerService.instance?.duration ?: 0
                    timeCurrent.text = formatTime((frac * dur).toLong())
                    true
                }
                MotionEvent.ACTION_UP -> {
                    seek.setProgressCompat((frac * max).toInt(), false)
                    userSeeking = false
                    PlayerService.instance?.let { s -> s.seekTo((frac * s.duration).toInt()) }
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    userSeeking = false
                    true
                }
                else -> false
            }
        }
    }

    override fun onStart() {
        super.onStart()
        applyPlayerWindow()
        PlayerService.addListener(this)
        val s = PlayerService.instance
        if (s == null) {
            // 没有播放会话时不必拉起服务，直接退出
            if (Prefs.session.isEmpty()) {
                finish()
                return
            }
            // 从桌面小组件直接进入时服务可能已被系统回收：拉起服务并短暂等待
            waitingRestore = 3
            PlayerService.startWithAction(this, PlayerService.ACTION_RESUME)
            bindWhenServiceReady()
            return
        }
        bindFromService(s)
    }

    private fun bindFromService(s: PlayerService) {
        bindSong(s.currentSong)
        syncPlaybackPosition(s)
        setPlayIcon(s.playing, animate = false)
        updateModeIcon(s.mode)
    }

    /** 服务尚未就绪时的短轮询；仍然拿不到当前歌曲则退出播放页 */
    private fun bindWhenServiceReady() {
        if (waitingRestore <= 0) {
            if (PlayerService.instance?.currentSong == null) finish()
            return
        }
        waitingRestore--
        window.decorView.postDelayed({
            if (isFinishing || isDestroyed) return@postDelayed
            val s = PlayerService.instance
            if (s?.currentSong != null) bindFromService(s) else bindWhenServiceReady()
        }, 250)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus) return
        // 旧版本从弹窗（如“译”）返回时系统会恢复状态栏，而窗口标记仍是全屏，
        // 仅比较 systemUiVisibility 会跳过重新应用；这里统一重设一次。
        applyPlayerWindow()
        if (Build.VERSION.SDK_INT < 21) {
            window.decorView.postDelayed({ if (hasWindowFocus()) applyPlayerWindow() }, 120)
        }
    }

    override fun onStop() {
        PlayerService.removeListener(this)
        super.onStop()
    }

    /** 播放页窗口模式：防熄屏 + 全屏（隐藏顶部状态栏），设置修改后再次进入生效 */
    private fun applyPlayerWindow() {
        if (Prefs.keepScreenOn) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        val fullscreen = Prefs.playerFullscreen && isLand
        if (Build.VERSION.SDK_INT < 21) {
            // Android 4.x 没有 WindowInsetsController：窗口标记 + systemUiVisibility 双重控制。
            // 弹窗关闭后系统会恢复状态栏，而窗口标记不会变；addFlags/clearFlags 每次都会
            // 触发窗口属性重新下发，这是旧版本能可靠恢复全屏的关键。
            if (fullscreen) {
                window.addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN)
            } else {
                window.clearFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN)
            }
            window.decorView.systemUiVisibility =
                if (fullscreen) View.SYSTEM_UI_FLAG_FULLSCREEN else View.SYSTEM_UI_FLAG_VISIBLE
        } else {
            val controller = WindowCompat.getInsetsController(window, window.decorView)
            controller.systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            if (fullscreen) {
                controller.hide(WindowInsetsCompat.Type.statusBars())
            } else {
                controller.show(WindowInsetsCompat.Type.statusBars())
            }
        }
    }

    /** 暂停时没有进度回调，进入页面需要主动同步一次已缓存的播放位置 */
    private fun syncPlaybackPosition(s: PlayerService) {
        val pos = s.position
        timeCurrent.text = formatTime(pos.toLong())
        if (s.duration > 0) {
            val max = seek.max.coerceAtLeast(1)
            val target = (pos.toLong() * max / s.duration).toInt().coerceIn(0, max)
            seek.setProgressCompat(target, false)
        }
    }

    private fun bindSong(song: Song?) {
        if (song == null) return
        songName.text = song.name
        songArtist.text = song.artists
        ImageLoader.load(cover, song.cover, 600)
        seekAnim?.cancel()
        seek.setProgressCompat(0, false)
        timeTotal.text = formatTime(song.duration)
        btnLike.setImageResource(
            if (LikedStore.contains(song.id)) R.drawable.ic_heart_filled else R.drawable.ic_heart
        )
        if (song.id != songId) {
            songId = song.id
            loadLyric(song.id)
        }
    }

    private fun loadLyric(id: Long) {
        lyrics = emptyList()
        currentLyricIndex = -1
        lyricLoading = true
        buildLyricRows()
        updateLyricEmpty()
        // 命中内存缓存：旋转屏幕/重进播放页不再重复请求
        lyricCache.get(id)?.let {
            lyricLoading = false
            applyLyrics(it)
            return
        }
        Api.lyric(id) { r ->
            if (isFinishing || isDestroyed) return@lyric
            lyricLoading = false
            r.onSuccess {
                lyricCache.put(id, it)
                applyLyrics(it)
            }.onFailure {
                syncLyricVisibility()
            }
        }
    }

    private fun applyLyrics(list: List<LyricLine>) {
        lyrics = list
        buildLyricRows()
        applyTransFlags()
        syncLyricVisibility()
    }

    /** 整表构建歌词行（源码 lyrics.vue 同款结构：行=原文+译文，active 放大、其余缩小） */
    private fun buildLyricRows() {
        lyricScrollAnim?.cancel()
        lyricContainer.removeAllViews()
        lyricRows.clear()
        // 去掉首尾留白：首行贴顶、末行贴底（触顶/触底），横竖屏行为一致
        lyricContainer.setPadding(0, 0, 0, 0)
        currentLyricIndex = -1
        val density = resources.displayMetrics.density
        val padH = (18 * density).toInt()
        val padV = (12 * density).toInt()
        val mainColor = lyricMainColor
        val transColor = lyricTransColor
        for (line in lyrics) {
            val row = LinearLayout(this)
            row.orientation = LinearLayout.VERTICAL
            row.gravity = Gravity.CENTER_HORIZONTAL
            row.setPadding(padH, padV, padH, padV)
            row.alpha = 0.45f
            row.scaleX = 0.90f
            row.scaleY = 0.90f
            val main = TextView(this)
            main.gravity = Gravity.CENTER
            main.maxLines = 2
            main.ellipsize = android.text.TextUtils.TruncateAt.END
            main.textSize = Prefs.lyricSize.toFloat()
            main.setTextColor(mainColor)
            main.text = line.text
            val trans = TextView(this)
            trans.gravity = Gravity.CENTER
            trans.maxLines = 2
            trans.textSize = Prefs.lyricSize * 0.925f
            trans.setTextColor(transColor)
            row.addView(main, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            row.addView(trans, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            val seekListener = View.OnClickListener {
                PlayerService.instance?.seekTo(line.time.toInt())
            }
            main.setOnClickListener(seekListener)
            trans.setOnClickListener(seekListener)
            // 行内空白（文字两侧）点击返回封面
            row.setOnClickListener { if (!isLand && lyricShown) toggleLyric() }
            lyricRows.add(row)
            lyricContainer.addView(row, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        }
    }

    private val isLand: Boolean
        get() = resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE

    private fun updateLyricEmpty() {
        // 歌词模式下无歌词才提示；此时 lyricScroll 因无内容而 GONE，不能以它是否可见为判据
        val lyricMode = isLand || lyricShown
        lyricEmpty.visibility =
            if (lyricMode && !lyricLoading && lyrics.isEmpty()) View.VISIBLE else View.GONE
    }

    private fun toggleLyric() {
        if (isLand) return
        lyricShown = !lyricShown
        syncLyricVisibility()
    }

    /** 竖屏：封面/歌词二选一；横屏：封面、歌词、进度同屏。无翻译/注音的歌曲隐藏"译" */
    private fun syncLyricVisibility() {
        val hasAux = lyrics.any { it.trans != null || it.roma != null }
        if (isLand) {
            cover.visibility = View.VISIBLE
            lyricScroll.visibility = if (lyrics.isNotEmpty()) View.VISIBLE else View.GONE
            songName.visibility = View.VISIBLE
            songArtist.visibility = View.VISIBLE
            btnTrans.visibility = if (hasAux) View.VISIBLE else View.GONE
        } else {
            cover.visibility = if (lyricShown) View.GONE else View.VISIBLE
            lyricScroll.visibility = if (lyricShown && lyrics.isNotEmpty()) View.VISIBLE else View.GONE
            songName.visibility = if (lyricShown) View.GONE else View.VISIBLE
            songArtist.visibility = if (lyricShown) View.GONE else View.VISIBLE
            btnTrans.visibility = if (lyricShown && hasAux) View.VISIBLE else View.GONE
        }
        updateLyricEmpty()
        applyLyricMargins()
    }

    /**
     * 竖屏播放页把控制区移到了封面正下方，歌词因此需要让出底部控制区的高度，
     * 否则最后几行会滚到按钮下面。
     */
    private fun setupLyricArea() {
        val bottom = findViewById<View>(R.id.player_bottom) ?: return
        bottom.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            applyLyricMargins()
        }
    }

    private fun applyLyricMargins() {
        if (isLand) return
        val bottom = findViewById<View>(R.id.player_bottom) ?: return
        val margin = if (lyricShown) bottom.height else 0
        bindBottomMargin(lyricScroll, margin)
        bindBottomMargin(lyricEmpty, margin)
    }

    private fun bindBottomMargin(v: View, margin: Int) {
        val lp = v.layoutParams as? android.view.ViewGroup.MarginLayoutParams ?: return
        if (lp.bottomMargin == margin) return
        lp.bottomMargin = margin
        v.layoutParams = lp
    }

    /** 日语歌：翻译与注音二选一；非日语歌：直接切换中文翻译显示 */
    private fun onTransClick() {
        val hasTrans = lyrics.any { it.trans != null }
        val hasRoma = lyrics.any { it.roma != null }
        if (!hasRoma) {
            if (!hasTrans) return
            Prefs.auxMode =
                if (Prefs.auxMode == Prefs.AUX_TRANS) Prefs.AUX_NONE else Prefs.AUX_TRANS
            applyTransFlags()
            return
        }

        val modes = ArrayList<Int>(3)
        val labels = ArrayList<String>(3)
        modes.add(Prefs.AUX_NONE)
        labels.add(getString(R.string.opt_none))
        if (hasTrans) {
            modes.add(Prefs.AUX_TRANS)
            labels.add(getString(R.string.opt_trans))
        }
        if (hasRoma) {
            modes.add(Prefs.AUX_ROMA)
            labels.add(getString(R.string.opt_roma))
        }
        if (labels.size <= 1) return

        val current = modes.indexOf(Prefs.auxMode).coerceAtLeast(0)
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.trans_dialog_title)
            .setSingleChoiceItems(labels.toTypedArray(), current) { dialog, which ->
                Prefs.auxMode = modes[which]
                applyTransFlags()
                dialog.dismiss()
            }
            .show()
        ThemeAccent.applyDialog(dialog, this)
    }

    private fun applyTransFlags() {
        val mode = Prefs.auxMode
        for (i in lyrics.indices) {
            val line = lyrics[i]
            val row = lyricRows.getOrNull(i) ?: continue
            val trans = row.getChildAt(1) as TextView
            val text = when (mode) {
                Prefs.AUX_TRANS -> line.trans
                Prefs.AUX_ROMA -> line.roma
                else -> null
            }
            if (text.isNullOrEmpty()) {
                trans.visibility = View.GONE
            } else {
                trans.visibility = View.VISIBLE
                trans.text = text
            }
        }
        updateTransBtn()
    }

    private fun updateTransBtn() {
        val hasTrans = lyrics.any { it.trans != null }
        val hasRoma = lyrics.any { it.roma != null }
        val on = when (Prefs.auxMode) {
            Prefs.AUX_TRANS -> hasTrans
            Prefs.AUX_ROMA -> hasRoma
            else -> false
        }
        btnTrans.alpha = if (on) 1f else 0.45f
    }

    private fun toggleLike() {
        val s = PlayerService.instance ?: return
        val song = s.currentSong ?: return
        if (!Prefs.loggedIn) {
            Toast.makeText(this, R.string.not_logged_in, Toast.LENGTH_SHORT).show()
            return
        }
        val now = !LikedStore.contains(song.id)
        Api.like(song.id, now) { r ->
            if (r.isSuccess) {
                LikedStore.setLiked(song.id, now)
                // 同步桌面小组件的红心状态
                PlayerWidget.update(this)
                // 回调期间可能已切歌/退出，只有仍展示这首歌时才更新按钮状态
                val s2 = PlayerService.instance
                if (!isFinishing && !isDestroyed && s2?.currentSong?.id == song.id) {
                    btnLike.setImageResource(if (now) R.drawable.ic_heart_filled else R.drawable.ic_heart)
                    bounce(btnLike)
                }
            } else {
                Toast.makeText(this, r.exceptionOrNull()?.message, Toast.LENGTH_SHORT).show()
            }
        }
    }

    // ---------- 封面下载 ----------

    private var pendingCoverSong: Song? = null

    private fun promptDownloadCover() {
        val song = PlayerService.instance?.currentSong ?: return
        if (song.cover.isNullOrEmpty()) {
            Toast.makeText(this, R.string.no_cover, Toast.LENGTH_SHORT).show()
            return
        }
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.download_cover)
            .setMessage(R.string.download_cover_message)
            .setPositiveButton(R.string.download) { _, _ -> startCoverDownload(song) }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
        ThemeAccent.applyDialog(dialog, this)
    }

    private fun startCoverDownload(song: Song) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q &&
            ContextCompat.checkSelfPermission(
                this, android.Manifest.permission.WRITE_EXTERNAL_STORAGE
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            pendingCoverSong = song
            ActivityCompat.requestPermissions(
                this, arrayOf(android.Manifest.permission.WRITE_EXTERNAL_STORAGE), REQ_WRITE_STORAGE
            )
            return
        }
        ImageLoader.bitmap(song.cover, 1200) { bmp ->
            if (bmp == null) {
                runOnUiThread {
                    if (!isFinishing) {
                        Toast.makeText(this, R.string.cover_save_failed, Toast.LENGTH_SHORT).show()
                    }
                }
                return@bitmap
            }
            runOnUiThread { if (!isFinishing) saveCoverBitmap(bmp, song.id) }
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_WRITE_STORAGE) {
            val song = pendingCoverSong
            pendingCoverSong = null
            if (song != null && grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
                startCoverDownload(song)
            }
        }
    }

    private fun saveCoverBitmap(bmp: Bitmap, songId: Long) {
        Thread {
            val name = "YesPlayMusic_${songId}_${System.currentTimeMillis()}.jpg"
            var ok = false
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val values = ContentValues().apply {
                        put(MediaStore.Images.Media.DISPLAY_NAME, name)
                        put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                        put(
                            MediaStore.Images.Media.RELATIVE_PATH,
                            Environment.DIRECTORY_PICTURES + "/YesPlayMusic"
                        )
                        put(MediaStore.Images.Media.IS_PENDING, 1)
                    }
                    val uri = contentResolver.insert(
                        MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values
                    )
                    if (uri != null) {
                        contentResolver.openOutputStream(uri)?.use {
                            bmp.compress(Bitmap.CompressFormat.JPEG, 95, it)
                        }
                        values.clear()
                        values.put(MediaStore.Images.Media.IS_PENDING, 0)
                        contentResolver.update(uri, values, null, null)
                        ok = true
                    }
                } else {
                    @Suppress("DEPRECATION")
                    val dir = java.io.File(
                        Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES),
                        "YesPlayMusic",
                    )
                    if (dir.exists() || dir.mkdirs()) {
                        java.io.FileOutputStream(java.io.File(dir, name)).use {
                            bmp.compress(Bitmap.CompressFormat.JPEG, 95, it)
                        }
                        ok = true
                    }
                }
            } catch (_: Exception) {
            }
            runOnUiThread {
                if (!isFinishing) {
                    Toast.makeText(
                        this,
                        if (ok) R.string.cover_saved else R.string.cover_save_failed,
                        Toast.LENGTH_SHORT,
                    ).show()
                }
            }
        }.start()
    }

    /** 播放列表面板：包含当前歌曲，按真实播放顺序展示，当前歌曲用主题色强调 */
    private fun showQueue() {
        val s = PlayerService.instance ?: return
        val entries = s.queueWindow(1, 8)
        if (entries.isEmpty()) return
        val labels = entries.map { "${it.song.name} - ${it.song.artists}" }
        val activeColor = ThemeAccent.primary(this)
        val normalColor = com.google.android.material.color.MaterialColors.getColor(
            btnQueue, com.google.android.material.R.attr.colorOnSurface, 0
        )
        val adapter = object : android.widget.ArrayAdapter<String>(
            this, android.R.layout.simple_list_item_1, labels
        ) {
            override fun getView(
                position: Int,
                convertView: View?,
                parent: android.view.ViewGroup,
            ): View {
                val v = super.getView(position, convertView, parent) as TextView
                v.setTextColor(if (entries[position].current) activeColor else normalColor)
                return v
            }
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.player_queue)
            .setAdapter(adapter) { _, which ->
                PlayerService.instance?.playAt(entries[which].index)
            }
            .show()
    }

    /** 加号：列出我的自建歌单，并支持先新建再把当前歌曲加入 */
    private fun showAddToPlaylist() {
        val song = PlayerService.instance?.currentSong ?: return
        if (!Prefs.loggedIn) {
            Toast.makeText(this, R.string.not_logged_in, Toast.LENGTH_SHORT).show()
            return
        }
        Api.myCreatedPlaylists { r ->
            if (isFinishing || isDestroyed) return@myCreatedPlaylists
            if (r.isFailure) {
                Toast.makeText(this, r.exceptionOrNull()?.message, Toast.LENGTH_SHORT).show()
                return@myCreatedPlaylists
            }
            val list = r.getOrNull().orEmpty()
            val labels = ArrayList<String>(list.size + 1)
            labels.add(getString(R.string.playlist_create_new))
            for (p in list) labels.add(p.name)
            MaterialAlertDialogBuilder(this)
                .setTitle(R.string.add_to_playlist)
                .setItems(labels.toTypedArray()) { _, which ->
                    if (which == 0) showCreatePlaylist(song)
                    else addToPlaylist(list[which - 1].id, song)
                }
                .show()
        }
    }

    private fun showCreatePlaylist(song: Song) {
        val input = EditText(this).apply {
            hint = getString(R.string.playlist_name_hint)
            inputType = InputType.TYPE_CLASS_TEXT
        }
        val pad = (20 * resources.displayMetrics.density).toInt()
        val container = android.widget.FrameLayout(this).apply {
            setPadding(pad, pad / 2, pad, 0)
            addView(input, android.widget.FrameLayout.LayoutParams(
                android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                android.widget.FrameLayout.LayoutParams.WRAP_CONTENT))
        }
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.playlist_create_new)
            .setView(container)
            .setPositiveButton(R.string.playlist_create) { _, _ ->
                val name = input.text?.toString()?.trim().orEmpty()
                if (name.isEmpty()) {
                    Toast.makeText(this, R.string.playlist_name_empty, Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                Api.createPlaylist(name) { r ->
                    if (isFinishing || isDestroyed) return@createPlaylist
                    r.onSuccess { id -> addToPlaylist(id, song) }
                        .onFailure {
                            Toast.makeText(this, R.string.playlist_create_failed, Toast.LENGTH_SHORT).show()
                        }
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
        ThemeAccent.applyDialog(dialog, this)
    }

    private fun addToPlaylist(pid: Long, song: Song) {
        Api.addSongToPlaylist(pid, song.id) { r ->
            if (isFinishing || isDestroyed) return@addSongToPlaylist
            Toast.makeText(
                this,
                if (r.isSuccess) R.string.playlist_added else R.string.playlist_add_failed,
                Toast.LENGTH_SHORT,
            ).show()
        }
    }

    private fun updateModeIcon(mode: Int) {
        btnMode.setImageResource(
            when (mode) {
                PlayerService.MODE_LOOP_ONE -> R.drawable.ic_repeat_one
                PlayerService.MODE_SHUFFLE -> R.drawable.ic_shuffle
                else -> R.drawable.ic_repeat
            }
        )
    }

    // ---------- Listener ----------

    override fun onSongChanged(song: Song?) {
        runOnUiThread { bindSong(song) }
    }

    override fun onPlayStateChanged(playing: Boolean) {
        runOnUiThread {
            setPlayIcon(playing, animate = true)
            if (!playing) PlayerService.instance?.let { syncPlaybackPosition(it) }
        }
    }

    /** M3 图标切换：先 90ms 加速淡出，换图后 180ms 减速淡入 */
    private fun setPlayIcon(playing: Boolean, animate: Boolean) {
        if (playIconState == playing) return
        playIconState = playing
        val res = if (playing) R.drawable.ic_pause else R.drawable.ic_play
        btnPlay.animate().cancel()
        if (!animate) {
            btnPlay.setImageResource(res)
            btnPlay.alpha = 1f
            return
        }
        btnPlay.animate().alpha(0f).setDuration(90)
            .setInterpolator(emphasizedAccelerate())
            .withEndAction {
                btnPlay.setImageResource(res)
                btnPlay.animate().alpha(1f).setDuration(180)
                    .setInterpolator(emphasizedDecelerate()).start()
            }.start()
    }

    /** M3 按压反馈：控件自 0.82 缩放回弹到原尺寸 */
    private fun bounce(v: View) {
        v.animate().cancel()
        v.scaleX = 0.82f
        v.scaleY = 0.82f
        v.animate().scaleX(1f).scaleY(1f).setDuration(250)
            .setInterpolator(emphasizedDecelerate()).start()
    }

    override fun onProgress(positionMs: Int, durationMs: Int) {
        runOnUiThread {
            if (userSeeking) return@runOnUiThread
            timeCurrent.text = formatTime(positionMs.toLong())
            if (durationMs > 0) {
                val max = seek.max.coerceAtLeast(1)
                val target = (positionMs.toLong() * max / durationMs).toInt().coerceIn(0, max)
                animateSeek(target)
            }
            // 自动起播不一定回调 onPlayStateChanged，随进度兜底同步图标
            PlayerService.instance?.let { if (it.playing != playIconState) setPlayIcon(it.playing, false) }
            // 横屏歌词常显，同样需要追踪高亮
            if (lyricShown || isLand) updateLyricPosition(positionMs)
        }
    }

    /** 进度条连贯前进：在两次 500ms 进度回调之间做线性补间，避免"一节一节"的段落感 */
    private fun animateSeek(target: Int) {
        val from = seek.progress
        if (from == target) return
        seekAnim?.cancel()
        seekAnim = ValueAnimator.ofInt(from, target).apply {
            duration = 500
            interpolator = linearInterpolator()
            addUpdateListener { seek.setProgressCompat(it.animatedValue as Int, false) }
            start()
        }
    }

    private fun updateLyricPosition(pos: Int) {
        if (lyrics.isEmpty()) return
        var lo = 0
        var hi = lyrics.size - 1
        var idx = -1
        while (lo <= hi) {
            val mid = (lo + hi) / 2
            if (lyrics[mid].time <= pos) {
                idx = mid
                lo = mid + 1
            } else hi = mid - 1
        }
        if (idx != currentLyricIndex) {
            val prev = currentLyricIndex
            currentLyricIndex = idx
            setLineActive(prev, false)
            setLineActive(idx, true)
            scrollToLine(idx)
        }
    }

    /**
     * 高亮：当前行放大到 1.06、完全不透明并使用自定义主题色；
     * 其余行缩到 0.90、透明度 0.45，形成明显的亮度层次。
     * 当前行的翻译/注音与主歌词一起使用主题色强调。
     */
    private fun setLineActive(idx: Int, active: Boolean) {
        val row = lyricRows.getOrNull(idx) ?: return
        animateLyricColors(row, active)
        val s = if (active) 1.06f else 0.90f
        row.animate()
            .scaleX(s).scaleY(s)
            .alpha(if (active) 1f else 0.45f)
            .setDuration(300)
            .setInterpolator(emphasizedDecelerate())
            .start()
    }

    /**
     * 歌词颜色渐变：主题色与常规文字色之间的切换与缩放同步（300ms）。
     * 上一行退场与下一行入场同时进行，避免颜色瞬间跳变。
     */
    private fun animateLyricColors(row: LinearLayout, active: Boolean) {
        val main = row.getChildAt(0) as? TextView ?: return
        val trans = row.getChildAt(1) as? TextView
        // 同一行被连续触发时（快速切歌/拖动进度）先取消上一次颜色动画
        (main.tag as? ValueAnimator)?.cancel()

        val mainFrom = main.currentTextColor
        val mainTo = if (active) accentColor else lyricMainColor
        val transFrom = trans?.currentTextColor ?: 0
        val transTo = if (active) accentColor else lyricTransColor
        if (mainFrom == mainTo && transFrom == transTo) return

        val evaluator = ArgbEvaluator()
        val anim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 300
            interpolator = emphasizedDecelerate()
            addUpdateListener {
                val f = it.animatedValue as Float
                main.setTextColor(evaluator.evaluate(f, mainFrom, mainTo) as Int)
                if (trans != null) {
                    trans.setTextColor(evaluator.evaluate(f, transFrom, transTo) as Int)
                }
            }
        }
        main.tag = anim
        anim.start()
    }

    /** 当前行滚动到视口中央；目标限制在 [0, 最大可滚距离]，横竖屏一致的触顶/触底行为 */
    private fun scrollToLine(idx: Int) {
        val row = lyricRows.getOrNull(idx) ?: return
        if (lyricScroll.height <= 0 || lyricContainer.height <= 0) return
        val target = row.top + row.height / 2 - lyricScroll.height / 2
        val maxScroll = (lyricContainer.height - lyricScroll.height).coerceAtLeast(0)
        val clamped = target.coerceIn(0, maxScroll)
        val from = lyricScroll.scrollY
        if (Math.abs(clamped - from) < 2) return
        lyricScrollAnim?.cancel()
        lyricScrollAnim = ValueAnimator.ofInt(from, clamped).apply {
            duration = 500
            interpolator = lyricInterpolator()
            addUpdateListener { lyricScroll.scrollTo(0, it.animatedValue as Int) }
            start()
        }
    }

    /** 歌词滚动沿用原有曲线（源码同款缓动） */
    private fun lyricInterpolator(): Interpolator =
        PathInterpolatorCompat.create(0.25f, 0.46f, 0.45f, 0.94f)

    /** 线性插值（匀速，用于进度条连贯补间） */
    private fun linearInterpolator(): Interpolator =
        PathInterpolatorCompat.create(0f, 0f, 1f, 1f)

    /** M3 Emphasized decelerate（长时动效入场曲线） */
    private fun emphasizedDecelerate(): Interpolator =
        PathInterpolatorCompat.create(0.05f, 0.7f, 0.1f, 1f)

    /** M3 Emphasized accelerate（长时动效退场曲线） */
    private fun emphasizedAccelerate(): Interpolator =
        PathInterpolatorCompat.create(0.3f, 0f, 0.8f, 0.15f)

    private fun themeColor(attr: Int): Int {
        val tv = TypedValue()
        theme.resolveAttribute(attr, tv, true)
        return tv.data
    }

    private fun formatTime(ms: Long): String {
        val total = ms / 1000
        return String.format("%02d:%02d", total / 60, total % 60)
    }
}
