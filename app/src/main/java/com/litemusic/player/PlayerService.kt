package com.litemusic.player

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import android.widget.Toast
import com.litemusic.Api
import com.litemusic.AudioCache
import com.litemusic.HistoryStore
import com.litemusic.ImageLoader
import com.litemusic.Parser
import com.litemusic.Prefs
import com.litemusic.R
import com.litemusic.Song
import com.litemusic.ui.LikedStore
import com.litemusic.ui.PlayerActivity
import org.json.JSONArray
import org.json.JSONObject

/**
 * 后台播放服务：MediaPlayer + 前台通知 + 播放队列。
 * UI 通过静态 instance 与监听器交互（单进程，简单可靠）。
 */
class PlayerService : Service() {

    interface Listener {
        fun onSongChanged(song: Song?)
        fun onPlayStateChanged(playing: Boolean)
        fun onProgress(positionMs: Int, durationMs: Int)
    }

    companion object {
        private const val TAG = "LiteMusic-Player"
        const val ACTION_PLAY = "litemusic.PLAY"
        const val ACTION_RESUME = "litemusic.RESUME"
        const val ACTION_PAUSE = "litemusic.PAUSE"
        const val ACTION_PREV = "litemusic.PREV"
        const val ACTION_NEXT = "litemusic.NEXT"
        const val ACTION_STOP = "litemusic.STOP"
        /** 小组件红心：收藏/取消收藏当前歌曲 */
        const val ACTION_LIKE = "litemusic.LIKE"
        const val MODE_ORDER = 0
        const val MODE_LOOP_ONE = 1
        const val MODE_SHUFFLE = 2

        /**
         * 中途切歌时，真实播放不足该时长不计入听歌排行（短歌按半首判定）。
         * 避免连续点切歌曲把排行刷高。
         */
        private const val MIN_SCROBBLE_MS = 30_000L

        /**
         * 自然播完但真实播放不足该时长，视为播放器异常（缓存未完成即被判结束），
         * 不计入听歌排行，防止“瞬间播完”死循环刷出成百上千次播放。
         */
        private const val INSTANT_PLAY_MS = 3_000L

        var instance: PlayerService? = null

        /**
         * 私人FM 队尾补歌回调：首页在视图创建时注册、销毁时清空。
         * 服务播到 FM 队列末尾时调用它补拉新歌，而不是立刻回绕重播本批旧歌。
         */
        @JvmStatic
        var fmNeedMore: (() -> Unit)? = null

        /** FM 队尾补歌的最长等待时间，超时后回绕兜底，避免停在队尾无声 */
        private const val FM_WAIT_TIMEOUT_MS = 10_000L

        /**
         * 监听器弱引用：页面在 onStop 注销是约定，但若因异常路径漏掉，
         * 持有强引用会把已销毁的 Activity 永久留在静态列表里造成泄漏。
         */
        private val listenerRefs = ArrayList<java.lang.ref.WeakReference<Listener>>()

        fun addListener(listener: Listener) {
            synchronized(listenerRefs) {
                listenerRefs.removeAll { it.get() == null || it.get() === listener }
                listenerRefs.add(java.lang.ref.WeakReference(listener))
            }
        }

        fun removeListener(listener: Listener) {
            synchronized(listenerRefs) {
                listenerRefs.removeAll { it.get() == null || it.get() === listener }
            }
        }

        /** 回调前取快照，避免遍历期间列表被修改 */
        private fun listenerSnapshot(): List<Listener> = synchronized(listenerRefs) {
            listenerRefs.removeAll { it.get() == null }
            listenerRefs.mapNotNull { it.get() }
        }

        fun ensureStarted(ctx: Context) {
            val i = Intent(ctx, PlayerService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                PlayerCompat26.startForegroundService(ctx, i)
            } else {
                ctx.startService(i)
            }
        }

        /**
         * 以指定动作拉起服务（小组件广播使用）。
         * Android 8+ 必须走 startForegroundService，服务在 onCreate 中立即转为前台，
         * 否则桌面进程在后台 startService 会抛异常。
         */
        fun startWithAction(ctx: Context, action: String) {
            try {
                val i = Intent(ctx, PlayerService::class.java).setAction(action)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    PlayerCompat26.startForegroundService(ctx, i)
                } else {
                    ctx.startService(i)
                }
            } catch (_: Exception) {
            }
        }

        @JvmStatic
        private var pending: Pair<List<Song>, Int>? = null

        /** 待播放队列是否来自“已缓存的歌”（优先任意音质等级的本地文件） */
        @JvmStatic
        private var pendingCached = false

        /** 待播放队列是否为私人FM */
        @JvmStatic
        private var pendingFm = false

        /** UI 统一入口：播放某列表的第 index 首（服务未起则先起再播） */
        fun play(ctx: Context, songs: List<Song>, index: Int) {
            val s = instance
            if (s != null) {
                s.setQueue(songs, index)
            } else {
                pendingCached = false
                pendingFm = false
                pending = songs to index
                ensureStarted(ctx)
            }
        }

        /**
         * 播放私人FM队列：FM 忽略随机（顺序/随机模式下都按服务端推荐顺序播放），
         * 单曲循环照常生效；播到队尾时请求补歌而不是回绕。其余行为与 [play] 一致。
         */
        fun playFm(ctx: Context, songs: List<Song>, index: Int) {
            val s = instance
            if (s != null) {
                s.setQueue(songs, index, fm = true)
            } else {
                pendingCached = false
                pendingFm = true
                pending = songs to index
                ensureStarted(ctx)
            }
        }

        /** 播放缓存列表：优先本地文件，没有对应文件时才走网络补下 */
        fun playCached(ctx: Context, songs: List<Song>, index: Int) {
            val s = instance
            if (s != null) {
                s.setQueue(songs, index, cached = true)
            } else {
                pendingCached = true
                pending = songs to index
                ensureStarted(ctx)
            }
        }
    }

    private var mp: MediaPlayer? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private val handler = Handler(Looper.getMainLooper())
    private val audio by lazy { getSystemService(Context.AUDIO_SERVICE) as AudioManager }

    var queue: List<Song> = emptyList()
        private set
    var index: Int = -1
        private set
    var mode: Int = Prefs.playMode.coerceIn(MODE_ORDER, MODE_SHUFFLE)
        private set
    var playing: Boolean = false
        private set
    var duration: Int = 0
        private set

    /**
     * 当前播放位置（毫秒），供迷你播放条进度环等 UI 读取。
     * 暂停/停止时直接返回缓存值，避免在长时间暂停后从 UI 线程调用
     * MediaPlayer.currentPosition 阻塞主线程导致界面卡死。
     */
    private var lastPosition: Int = 0
    val position: Int
        get() = if (playing) {
            try {
                mp?.currentPosition?.also { lastPosition = it } ?: lastPosition
            } catch (e: Exception) {
                lastPosition
            }
        } else {
            lastPosition
        }

    val currentSong: Song? get() = queue.getOrNull(index)

    private var loadToken = 0
    private var lastNotifPlaying: Boolean? = null

    /** 当前播放会话是否已计入听歌排行，避免切歌与播完回调重复计数 */
    private var scrobbled = false

    /** 本段连续播放的起点（elapsedRealtime），暂停、切歌或结束时清零 */
    private var playingSince = 0L

    /** 当前歌曲累计真实播放毫秒数（不含暂停），用于判定是否构成一次有效收听 */
    private var playedMs = 0L

    /** 当前队列来自“已缓存的歌”：优先播放任意音质等级的本地缓存文件 */
    private var preferCached = false

    /** 当前队列是否私人FM：FM 只忽略随机（始终按推荐顺序），单曲循环照常生效 */
    var fmQueue: Boolean = false
        private set

    /** 正在等待 FM 队尾补歌，避免重复请求或提前回绕 */
    private var fmWaitingAppend = false

    /** 补歌超时兜底：网络长时间无响应时回绕，避免停在队尾无声 */
    private val fmWaitTimeout = Runnable { onFmNeedMoreFailed() }

    /**
     * 真实播放顺序（queue 下标）。顺序模式下即 0..n-1；
     * 随机模式下提前打乱好整轮顺序，播放列表面板展示的就是真实未来顺序。
     */
    private val order = ArrayList<Int>()
    private var orderPos = 0

    /** 播放列表面板条目：歌曲 + 是否为当前播放 + 队列下标 */
    data class QueueEntry(val song: Song, val current: Boolean, val index: Int)

    /** 用户主动停止服务后不再自动拉起 */
    private var stoppedByUser = false

    /**
     * 因音频焦点被外界（通话、其它播放器）占用而自动暂停。
     * 置位后若系统把焦点还回来（AUDIOFOCUS_GAIN），自动续播；
     * 任何非焦点原因的暂停（用户点暂停、耳机拔出）都会清零该标记。
     */
    private var pausedForFocus = false

    /**
     * 连续播放失败计数。达到队列长度后停止跳歌，
     * 防止整队不可播（VIP/无版权/接口异常）时后台无限循环请求、跑掉巨额流量。
     * 任一首成功开播即清零。
     */
    private var consecutiveFailures = 0

    /**
     * 连续“瞬间播完”的计数与时间戳。播完后对已结束的流 seekTo(0) 在部分设备上无效，
     * 会立刻再次触发 complete，形成秒级重启死循环（表现为暂停在 00:00、拖进度条无效）。
     */
    private var instantCompletionStreak = 0
    private var lastCompletionAt = 0L

    // ---- 系统媒体会话（锁屏/通知栏/耳机按键统一控制；仅 API 21+，实例见 PlayerCompat21） ----
    private var session21: Any? = null
    private var sessionArt: Bitmap? = null
    private val nm by lazy { getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager }

    private val ticker = object : Runnable {
        override fun run() {
            val p = mp
            if (p != null && playing) {
                val pos = try { p.currentPosition } catch (e: Exception) { lastPosition }
                lastPosition = pos
                for (l in listenerSnapshot()) l.onProgress(pos, duration)
                handler.postDelayed(this, 500)
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        createChannel()
        initMediaSession()
        startForegroundCompat(buildNotification())
        registerNoisy()
        registerMediaButtons()
        pending?.let {
            pending = null
            setQueue(it.first, it.second, pendingCached, pendingFm)
            pendingCached = false
            pendingFm = false
        }
        // 服务被小组件拉起时，立即把上次会话/空状态同步到小组件
        PlayerWidget.update(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_PLAY -> {
                if (queue.isEmpty()) restoreSession()
                togglePlay()
            }
            ACTION_RESUME -> {
                // 服务被系统回收后由保活闹钟拉起：恢复上次队列并继续播放
                if (queue.isEmpty() && restoreSession()) {
                    playCurrent()
                } else {
                    compatPlay()
                }
            }
            ACTION_PAUSE -> pause()
            ACTION_PREV -> {
                // 服务刚被拉起（队列为空）时先恢复上次会话，否则“上一首”不会有反应
                if (queue.isEmpty()) restoreSession()
                prev()
            }
            ACTION_NEXT -> {
                if (queue.isEmpty()) restoreSession()
                next()
            }
            ACTION_LIKE -> toggleLikeCurrent()
            ACTION_STOP -> {
                stoppedByUser = true
                clearSession()
                stopSelf()
                return START_NOT_STICKY
            }
        }
        return START_STICKY
    }

    /** 进程/服务被系统回收后，资源仍在时把服务拉回来继续播放 */
    override fun onTaskRemoved(rootIntent: Intent?) {
        if (!stoppedByUser && queue.isNotEmpty()) {
            val restart = Intent(this, PlayerService::class.java).setAction(ACTION_RESUME)
            var flags = PendingIntent.FLAG_UPDATE_CURRENT
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                flags = flags or PendingIntent.FLAG_IMMUTABLE
            }
            val pi = PendingIntent.getService(this, 100, restart, flags)
            try {
                val am = getSystemService(Context.ALARM_SERVICE) as android.app.AlarmManager
                am.set(
                    android.app.AlarmManager.ELAPSED_REALTIME_WAKEUP,
                    SystemClock.elapsedRealtime() + 1500,
                    pi,
                )
            } catch (_: Exception) {
            }
        }
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        scrobbleCurrent(completed = false)
        if (!stoppedByUser) saveSession()
        handler.removeCallbacks(ticker)
        try { unregisterReceiver(noisyReceiver) } catch (_: Exception) {}
        unregisterMediaButtons()
        releaseWakeLock()
        mp?.release()
        mp = null
        try { abandonAudioFocus() } catch (_: Exception) {}
        val s = session21
        if (s != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            PlayerCompat21.release(s)
        }
        session21 = null
        instance = null
        // 服务结束时把会话快照同步到小组件，桌面仍能显示上次播放的歌曲
        PlayerWidget.update(this)
        super.onDestroy()
    }

    // ---------- 对外播放控制 ----------

    fun setQueue(songs: List<Song>, startIndex: Int, cached: Boolean = false, fm: Boolean = false) {
        if (songs.isEmpty()) return
        // 新队列替换当前播放前，先结算上一首的播放记录
        scrobbleCurrent(completed = false)
        queue = songs
        preferCached = cached
        fmQueue = fm
        fmWaitingAppend = false
        handler.removeCallbacks(fmWaitTimeout)
        consecutiveFailures = 0
        val i = startIndex.coerceIn(0, songs.size - 1)
        index = i
        rebuildOrder(i)
        saveSession()
        playCurrent()
    }

    /**
     * 队列被外部在原地追加后调用（私人FM 临近队尾时补拉新歌）。
     * queue 与外部列表是同一实例，size 已增长；这里把新增下标并入真实播放顺序，
     * 否则顺序模式下 order 仍是旧快照，播到旧队尾会回绕到前几首，表现为“只在几首歌里循环”。
     */
    fun onQueueAppended(oldSize: Int) {
        val newSize = queue.size
        if (oldSize >= newSize) return
        if (order.isEmpty()) rebuildOrder(index)
        if (mode == MODE_SHUFFLE && !fmQueue) {
            val existing = order.toHashSet()
            val fresh = (oldSize until newSize).filterNot { existing.contains(it) }.shuffled()
            order.addAll(fresh)
        } else {
            for (i in oldSize until newSize) order.add(i)
        }
        saveSession()
        // 队尾等歌期间补到新歌：立即推进并起播，避免停在队尾无声
        if (fmQueue && fmWaitingAppend) {
            fmWaitingAppend = false
            handler.removeCallbacks(fmWaitTimeout)
            if (playing) advanceSequential()
        }
    }

    /**
     * 队列被外部从队首裁剪后调用（私人FM 滑动窗口只保留最近一段已听歌曲）。
     * queue 与外部列表是同一实例，size 已缩减；这里同步当前下标与真实播放顺序，
     * 否则 index / order / orderPos 会整体错位（表现为切歌跳到错误的歌或下标越界）。
     */
    fun onQueueTrimmed(removed: Int) {
        if (removed <= 0 || queue.isEmpty()) return
        index = if (index >= removed) index - removed else 0
        index = index.coerceIn(0, queue.size - 1)
        // FM 始终顺序播放，重建即可把 order 与新队列对齐，orderPos 落回当前歌曲
        rebuildOrder(index)
        // 队首被裁剪不影响"等补歌"状态，但旧超时回调已无意义，直接清掉
        fmWaitingAppend = false
        handler.removeCallbacks(fmWaitTimeout)
        saveSession()
    }

    fun togglePlay() {
        if (mp == null || duration == 0) {
            if (currentSong != null) {
                // 用户主动重新播放：给队列再一次机会
                consecutiveFailures = 0
                playCurrent()
            }
            return
        }
        if (playing) pause() else resume()
    }

    fun resume() {
        val p = mp ?: return
        // 焦点仍被通话/其它应用占用时不强行出声，等系统把焦点还回来再自动续播
        if (!requestAudioFocus()) return
        pausedForFocus = false
        try {
            p.start()
            playing = true
            // 恢复播放时重新开始累计有效收听时长（暂停期间不计）
            if (playingSince == 0L) playingSince = SystemClock.elapsedRealtime()
            notifyState()
            startTicker()
        } catch (e: Exception) {
        }
    }

    fun pause() {
        // 任何主动暂停（用户点暂停、耳机拔出、切歌）都取消"焦点恢复后自动续播"
        pausedForFocus = false
        val p = mp ?: return
        try {
            p.pause()
            // 先把这段播放时长记入账，再置为暂停
            accumulatePlayed()
            playing = false
            // 等待 FM 补歌期间暂停：取消超时，恢复播放后由播完回调重新触发
            fmWaitingAppend = false
            handler.removeCallbacks(fmWaitTimeout)
            // 立即停止进度轮询；暂停后不再触碰 MediaPlayer
            handler.removeCallbacks(ticker)
            releaseWakeLock()
            saveSession()
            notifyState()
        } catch (e: Exception) {
        }
    }

    /** 播放列表面板：直接跳到指定下标（顺序以当前真实播放顺序为准） */
    fun playAt(target: Int) {
        if (queue.isEmpty() || target !in queue.indices || target == index) return
        fmWaitingAppend = false
        handler.removeCallbacks(fmWaitTimeout)
        scrobbleCurrent(completed = false)
        val pos = order.indexOf(target)
        if (pos >= 0) {
            orderPos = pos
        } else {
            rebuildOrder(target)
        }
        index = target
        playCurrent()
    }

    /** 队列窗口：当前歌曲前后若干首，按真实播放顺序返回 */
    fun queueWindow(back: Int, ahead: Int): List<QueueEntry> {
        if (queue.isEmpty()) return emptyList()
        if (order.isEmpty()) rebuildOrder(index)
        if (mode == MODE_SHUFFLE && !fmQueue) ensureOrderAhead(ahead + 1)
        val out = ArrayList<QueueEntry>(back + ahead + 1)
        for (p in (orderPos - back)..(orderPos + ahead)) {
            val idx = order.getOrNull(p) ?: continue
            val song = queue.getOrNull(idx) ?: continue
            out.add(QueueEntry(song, p == orderPos, idx))
        }
        return out
    }

    private fun rebuildOrder(startIndex: Int) {
        order.clear()
        if (queue.isEmpty()) {
            orderPos = 0
            return
        }
        if (mode == MODE_SHUFFLE && !fmQueue) {
            val rest = queue.indices.filter { it != startIndex }.shuffled()
            order.add(startIndex)
            order.addAll(rest)
        } else {
            order.addAll(queue.indices)
        }
        orderPos = order.indexOf(startIndex).coerceAtLeast(0)
    }

    /** 随机模式：保证从当前位置往后至少还有 minAhead 首，用完时再追加一轮随机 */
    private fun ensureOrderAhead(minAhead: Int) {
        if (mode != MODE_SHUFFLE || fmQueue || queue.isEmpty()) return
        if (orderPos + minAhead < order.size) return
        val last = order.lastOrNull()
        val fresh = queue.indices.shuffled().toMutableList()
        // 避免新一轮第一首与上一首重复
        if (fresh.size > 1 && fresh.first() == last) {
            val t = fresh[0]
            fresh[0] = fresh[1]
            fresh[1] = t
        }
        order.addAll(fresh)
    }

    fun seekTo(ms: Int) {
        val p = mp ?: return
        try {
            p.seekTo(ms)
            lastPosition = ms
            updateSessionState()
            for (l in listenerSnapshot()) l.onProgress(ms, duration)
        } catch (e: Exception) {
        }
    }

    fun next() {
        if (queue.isEmpty()) return
        scrobbleCurrent(completed = false)
        if (order.isEmpty()) rebuildOrder(index)
        if (mode == MODE_SHUFFLE && !fmQueue) ensureOrderAhead(2)
        if (orderPos + 1 < order.size) {
            orderPos++
            index = order[orderPos]
        } else if (fmQueue && !fmWaitingAppend && fmNeedMore != null) {
            // 私人FM 队尾：先请求补歌，避免快速切歌时回绕重播本批旧歌
            fmWaitingAppend = true
            handler.removeCallbacks(fmWaitTimeout)
            handler.postDelayed(fmWaitTimeout, FM_WAIT_TIMEOUT_MS)
            fmNeedMore?.invoke()
            return
        } else {
            // 顺序/单曲循环模式：按队列顺序顺延
            fmWaitingAppend = false
            handler.removeCallbacks(fmWaitTimeout)
            index = (index + 1) % queue.size
            orderPos = order.indexOf(index).coerceAtLeast(0)
        }
        saveSession()
        playCurrent()
    }

    /** FM 补歌成功后推进到下一首（当前歌曲已在播完回调里结算，不重复上报） */
    private fun advanceSequential() {
        if (order.isEmpty()) rebuildOrder(index)
        if (orderPos + 1 >= order.size) return
        orderPos++
        index = order[orderPos]
        saveSession()
        playCurrent()
    }

    /**
     * 私人FM 补歌失败或超时：回绕兜底，避免停在队尾无声。
     * 由首页在请求失败时调用，或由 [fmWaitTimeout] 超时触发。
     */
    fun onFmNeedMoreFailed() {
        if (!fmQueue || !fmWaitingAppend) return
        fmWaitingAppend = false
        handler.removeCallbacks(fmWaitTimeout)
        if (queue.isEmpty() || !playing) return
        index = (index + 1) % queue.size
        orderPos = order.indexOf(index).coerceAtLeast(0)
        saveSession()
        playCurrent()
    }

    fun prev() {
        if (queue.isEmpty()) return
        fmWaitingAppend = false
        handler.removeCallbacks(fmWaitTimeout)
        scrobbleCurrent(completed = false)
        if (order.isEmpty()) rebuildOrder(index)
        if (orderPos > 0) {
            orderPos--
            index = order[orderPos]
        } else {
            index = if (index - 1 < 0) queue.size - 1 else index - 1
            orderPos = order.indexOf(index).coerceAtLeast(0)
        }
        saveSession()
        playCurrent()
    }

    fun cycleMode(): Int {
        mode = (mode + 1) % 3
        Prefs.playMode = mode
        rebuildOrder(index)
        return mode
    }

    // ---------- 内部 ----------

    // ---------- 会话持久化与保活 ----------

    private fun saveSession() {
        if (queue.isEmpty()) {
            clearSession()
            return
        }
        try {
            val arr = JSONArray()
            for (s in queue) arr.put(songJson(s))
            val o = JSONObject()
                .put("songs", arr)
                .put("index", index)
                .put("mode", mode)
                .put("cached", preferCached)
                .put("fm", fmQueue)
            Prefs.session = o.toString()
        } catch (_: Exception) {
        }
    }

    private fun clearSession() {
        Prefs.session = ""
    }

    /** 服务被回收后恢复上次队列；成功返回 true */
    private fun restoreSession(): Boolean {
        if (stoppedByUser) return false
        val raw = Prefs.session
        if (raw.isEmpty()) return false
        return try {
            val o = JSONObject(raw)
            val arr = o.optJSONArray("songs") ?: return false
            val songs = ArrayList<Song>(arr.length())
            for (i in 0 until arr.length()) {
                arr.optJSONObject(i)?.let { songs.add(Parser.songSnapshot(it)) }
            }
            if (songs.isEmpty()) return false
            queue = songs
            mode = o.optInt("mode", mode).coerceIn(MODE_ORDER, MODE_SHUFFLE)
            Prefs.playMode = mode
            preferCached = o.optBoolean("cached", false)
            fmQueue = o.optBoolean("fm", false)
            fmWaitingAppend = false
            index = o.optInt("index", 0).coerceIn(0, songs.size - 1)
            rebuildOrder(index)
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun songJson(s: Song): JSONObject {
        val o = JSONObject()
            .put("id", s.id)
            .put("name", s.name)
            .put("artists", s.artists)
            .put("artistId", s.artistId)
            .put("album", s.album)
            .put("albumId", s.albumId)
            .put("duration", s.duration)
            .put("cover", s.cover ?: "")
            .put("fee", s.fee)
            .put("offline", s.offline)
        val ar = JSONArray()
        for ((id, name) in s.artistList) ar.put(JSONArray().put(id).put(name))
        o.put("artistList", ar)
        return o
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "LiteMusic:Playback").apply {
                setReferenceCounted(false)
                acquire(6 * 60 * 60 * 1000L)
            }
        } catch (_: Exception) {
        }
    }

    private fun releaseWakeLock() {
        try {
            wakeLock?.takeIf { it.isHeld }?.release()
        } catch (_: Exception) {
        }
        wakeLock = null
    }

    private fun playCurrent() {
        val song = currentSong ?: return
        val token = ++loadToken
        scrobbled = false
        playedMs = 0L
        playingSince = 0L
        playing = false
        duration = 0
        lastPosition = 0
        // 强制刷新通知：暂停状态切歌时 lastNotifPlaying 未变化，不重置会保留旧歌名
        lastNotifPlaying = null
        handler.removeCallbacks(ticker)
        mp?.let { old ->
            mp = null
            handler.post { try { old.release() } catch (_: Exception) {} }
        }
        // 同步会话快照：进程被回收后小组件/恢复播放应拿到当前这首歌，而不是上次保存的旧歌
        saveSession()
        for (l in listenerSnapshot()) l.onSongChanged(song)
        notifyState()
        sessionArt = null
        updateSessionMeta()
        ImageLoader.bitmap(song.cover, 400) { bmp ->
            if (bmp != null && currentSong?.id == song.id) {
                sessionArt = bmp
                updateSessionMeta()
                // API 19/20 没有 MediaStyle 的异步封面，重建通知以显示大图
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.LOLLIPOP) {
                    lastNotifPlaying = null
                    updateNotif()
                }
            }
        }

        // 命中音频缓存：零流量直接本地播放，不再请求播放地址；
        // 缓存列表来的队列允许使用任意音质等级的本地文件（离线可播）
        loadCurrentSource(song, token)
    }

    /**
     * 单曲循环重开：不复用已播完的 MediaPlayer（对已结束的 HTTP 流 seekTo(0)
     * 在部分设备上无效并会立刻再次 complete，形成秒级重启死循环），而是重建播放器从 0 开始。
     * 此时歌曲通常已完整落盘，命中缓存直接本地播放；延迟一点避免与下载线程的落盘/重命名竞争。
     */
    private fun reloadCurrent() {
        val song = currentSong ?: return
        val token = ++loadToken
        scrobbled = false
        playedMs = 0L
        playingSince = 0L
        playing = false
        duration = 0
        lastPosition = 0
        handler.removeCallbacks(ticker)
        mp?.let { old ->
            mp = null
            handler.post { try { old.release() } catch (_: Exception) {} }
        }
        notifyState()
        handler.postDelayed({
            if (token == loadToken) loadCurrentSource(song, token)
        }, 300)
    }

    /** 按“本地缓存优先，其次在线边下边播”的规则加载指定歌曲 */
    private fun loadCurrentSource(song: Song, token: Int) {
        val local = if (preferCached) AudioCache.cachedAny(song.id) else AudioCache.cached(song.id)
        local?.let { file ->
            beginPlayback(file.absolutePath, song, token)
            return
        }

        Api.songUrl(song.id) { r ->
            if (token != loadToken) return@songUrl
            val url = r.getOrNull()
            if (url.isNullOrEmpty()) {
                val msg = if (song.needVip && !Prefs.loggedIn) getString(R.string.vip_login_required)
                else if (song.needVip) getString(R.string.vip_no_permission)
                else null
                failCurrent(song, token, msg)
                return@songUrl
            }
            // 先下载约 20 秒入磁盘，随后通过本地回环代理起播，剩余部分后台继续下载：
            // 既避免整首等待，又不会像直接流式播放那样在失败/循环时反复消耗流量。
            var readyDelivered = false
            AudioCache.stream(
                song,
                url,
                { token != loadToken },
                onReady = { source ->
                    readyDelivered = true
                    handler.post {
                        if (token != loadToken) return@post
                        beginPlayback(source, song, token)
                    }
                },
                onComplete = { file ->
                    if (file == null && !readyDelivered) {
                        // 起播前失败：走统一失败/跳歌处理；已起播则由 MediaPlayer 的
                        // onCompletion/onError 接管，避免重复切歌
                        handler.post {
                            if (token == loadToken && mp == null) {
                                failCurrent(song, token, null)
                            }
                        }
                    }
                },
            )
        }
    }

    /** 把本段连续播放时长结算进 playedMs；暂停、切歌、退出时调用 */
    private fun accumulatePlayed() {
        if (playing && playingSince > 0L) {
            val d = SystemClock.elapsedRealtime() - playingSince
            if (d > 0) playedMs += d
        }
        playingSince = 0L
    }

    /**
     * 结算当前歌曲的播放记录（听歌排行）。
     * 切歌、退出服务传 completed=false；自然播完传 true。
     *
     * 只有真实收听到足够时长才计入排行：自然播完至少响过 [INSTANT_PLAY_MS]，
     * 中途切歌至少听过 [MIN_SCROBBLE_MS]（短歌按半首）。同一首最多计一次。
     */
    private fun scrobbleCurrent(completed: Boolean) {
        if (!Prefs.loggedIn || scrobbled) return
        val song = currentSong ?: return
        accumulatePlayed()
        val totalMs = (if (duration > 0) duration else song.duration.toInt()).toLong()
        // 短歌按半首判定，普通歌曲至少真实播放 30 秒
        val needMs = minOf(MIN_SCROBBLE_MS, totalMs / 2).coerceAtLeast(1_000L)
        val valid = if (completed) {
            // 瞬间播完属于播放器异常，不能算一次收听
            playedMs >= minOf(INSTANT_PLAY_MS, needMs)
        } else {
            playedMs >= needMs
        }
        if (!valid) return
        val seconds = if (completed) (totalMs / 1000).toInt() else (playedMs / 1000).toInt()
        if (seconds < 1) return
        scrobbled = true
        Api.finishPlay(song.id, seconds)
    }

    /**
     * 播放失败统一处理：未达上限则延时跳下一首；
     * 连续失败达到队列长度（整队都不可播）时停止，杜绝后台死循环跑流量。
     */
    private fun failCurrent(song: Song, token: Int, reason: String?) {
        consecutiveFailures++
        if (consecutiveFailures >= queue.size.coerceAtLeast(1)) {
            Toast.makeText(this, R.string.play_fail_all, Toast.LENGTH_SHORT).show()
            playing = false
            notifyState()
            return
        }
        Toast.makeText(this, reason ?: getString(R.string.play_skip), Toast.LENGTH_SHORT).show()
        // 失败歌曲不留在索引上，直接顺延；由 next() 统一切歌，单曲循环下也不会重复递进
        handler.postDelayed({ if (token == loadToken) next() }, 1500)
    }

    private fun beginPlayback(path: String, song: Song, token: Int) {
        val p = MediaPlayer()
        mp = p
        try {
            p.setAudioStreamType(AudioManager.STREAM_MUSIC)
            // path 可以是本地缓存文件，也可以是 AudioStreamProxy 的本机 HTTP 地址
            p.setOnPreparedListener {
                if (token != loadToken) return@setOnPreparedListener
                if (!requestAudioFocus()) {
                    // 焦点被通话等占用，稍后用户可手动播放；先记录时长，保证进度条与播放按钮可用
                    duration = it.duration
                    playing = false
                    notifyState()
                    return@setOnPreparedListener
                }
                it.start()
                acquireWakeLock()
                // 从这一刻开始计入有效收听时长
                playedMs = 0L
                playingSince = SystemClock.elapsedRealtime()
                // 最近播放：真正起播时才上报，跳过的歌不会写进最近播放
                Api.startPlay(song.id)
                // 进入本地历史记录（最近 50 首不重复）
                currentSong?.let { song -> HistoryStore.record(song) }
                duration = it.duration
                lastPosition = 0
                playing = true
                consecutiveFailures = 0
                instantCompletionStreak = 0
                notifyState()
                startTicker()
                updateNotif()
            }
            p.setOnCompletionListener {
                if (token != loadToken) return@setOnCompletionListener
                val now = SystemClock.elapsedRealtime()
                instantCompletionStreak =
                    if (now - lastCompletionAt < 1_500L) instantCompletionStreak + 1 else 0
                lastCompletionAt = now
                scrobbleCurrent(completed = true)
                if (instantCompletionStreak >= 2) {
                    // 连续瞬间播完：播放器已无法正常重开，直接切歌兜底，避免死循环
                    Log.w(TAG, "instant completion x$instantCompletionStreak, skip to next")
                    instantCompletionStreak = 0
                    next()
                    return@setOnCompletionListener
                }
                if (mode == MODE_LOOP_ONE) {
                    // 单曲循环：本次已按整首时长上报，重新创建播放器从 0 播放
                    reloadCurrent()
                } else {
                    next()
                }
            }
            p.setOnErrorListener { _, what, extra ->
                if (token != loadToken) return@setOnErrorListener true
                Log.w(TAG, "MediaPlayer error what=$what extra=$extra")
                playing = false
                handler.removeCallbacks(ticker)
                // 出错的播放器不可再用（play 按钮会一直无效），释放后交给统一失败处理跳下一首
                if (mp === p) mp = null
                handler.post { try { p.release() } catch (_: Exception) {} }
                notifyState()
                handler.post {
                    if (token == loadToken) {
                        failCurrent(song, token, getString(R.string.play_error, what, extra))
                    }
                }
                true
            }
            p.setDataSource(path)
            p.prepareAsync()
        } catch (e: Exception) {
            Toast.makeText(this, R.string.play_cannot_open, Toast.LENGTH_SHORT).show()
            try { p.release() } catch (_: Exception) {}
            if (mp === p) mp = null
            playing = false
            notifyState()
        }
    }

    private fun notifyState() {
        for (l in listenerSnapshot()) l.onPlayStateChanged(playing)
        updateSessionState()
        updateNotif()
        // 播放/暂停、切歌都会经过这里，小组件随播放器状态同步
        PlayerWidget.update(this)
    }

    /** 小组件红心：收藏/取消收藏当前歌曲，结果同步回小组件 */
    private fun toggleLikeCurrent() {
        val song = currentSong ?: return
        if (!Prefs.loggedIn) {
            Toast.makeText(this, R.string.not_logged_in, Toast.LENGTH_SHORT).show()
            return
        }
        val now = !LikedStore.contains(song.id)
        Api.like(song.id, now) { r ->
            if (r.isSuccess) LikedStore.setLiked(song.id, now)
            PlayerWidget.update(this)
        }
    }

    // ---------- 系统媒体会话 ----------

    private fun initMediaSession() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            session21 = PlayerCompat21.createSession(this)
        }
    }

    private fun updateSessionMeta() {
        val s = session21 ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) PlayerCompat21.updateMeta(this, s)
    }

    private fun updateSessionState() {
        val s = session21 ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) PlayerCompat21.updateState(this, s)
    }

    private fun startTicker() {
        handler.removeCallbacks(ticker)
        handler.postDelayed(ticker, 500)
    }

    // ---------- 通知栏 ----------

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            PlayerCompat26.createPlaybackChannel(
                this, nm, getString(R.string.notification_channel_playback)
            )
        }
    }

    private fun startForegroundCompat(n: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            PlayerCompat29.startForegroundMedia(this, 1, n)
        } else {
            startForeground(1, n)
        }
    }

    private fun pi(action: String): PendingIntent {
        val i = Intent(this, PlayerService::class.java).setAction(action)
        var flags = PendingIntent.FLAG_UPDATE_CURRENT
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) flags = flags or PendingIntent.FLAG_IMMUTABLE
        return PendingIntent.getService(this, action.hashCode(), i, flags)
    }

    private fun contentIntent(): PendingIntent {
        var flags = PendingIntent.FLAG_UPDATE_CURRENT
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) flags = flags or PendingIntent.FLAG_IMMUTABLE
        return PendingIntent.getActivity(this, 0, Intent(this, PlayerActivity::class.java), flags)
    }

    /** 基础通知（API 1 可用字段）；21+ 的 MediaStyle/按钮由 PlayerCompat21 追加 */
    internal fun compatBaseBuilder(): Notification.Builder {
        val b = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
            PlayerCompat26.baseBuilder(this)
        else
            @Suppress("DEPRECATION") Notification.Builder(this)
        b.setSmallIcon(
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) R.drawable.ic_music_note
            else R.drawable.ic_stat_music
        )
            .setContentIntent(contentIntent())
            .setOngoing(true)
        return b
    }

    private fun buildNotification(): Notification {
        val song = currentSong
        val builder = compatBaseBuilder()
            .setContentTitle(song?.name ?: "YesPlayMusic")
            .setContentText(song?.let { "${it.artists} - ${it.album}" } ?: getString(R.string.notification_open_tip))
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            PlayerCompat21.decorate(this, session21, builder)
        } else {
            // API 19/20 无 MediaStyle：用基础通知 + 三个操作按钮保持可控性
            sessionArt?.let { builder.setLargeIcon(it) }
            addLegacyActions(builder)
        }
        return builder.build()
    }

    /** API 19/20 通知栏操作按钮（系统媒体图标，均为系统自带位图） */
    @Suppress("DEPRECATION")
    private fun addLegacyActions(b: Notification.Builder) {
        b.addAction(
            android.R.drawable.ic_media_previous,
            getString(R.string.notif_prev),
            pi(ACTION_PREV)
        )
        b.addAction(
            if (playing) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play,
            getString(if (playing) R.string.notif_pause else R.string.notif_play),
            pi(ACTION_PLAY)
        )
        b.addAction(
            android.R.drawable.ic_media_next,
            getString(R.string.notif_next),
            pi(ACTION_NEXT)
        )
    }

    private fun updateNotif(large: Bitmap? = null) {
        if (lastNotifPlaying == playing && large == null) return
        lastNotifPlaying = playing
        if (large != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            nm.notify(1, PlayerCompat21.buildWithArt(this, session21, large))
            return
        }
        nm.notify(1, buildNotification())
    }

    // ---- PlayerCompat21 桥接（不暴露 API 21+ 类型） ----

    internal fun piCompat(action: String): PendingIntent = pi(action)
    internal fun compatArt(): Bitmap? = sessionArt
    internal fun compatIsInstance(): Boolean = instance === this
    internal fun compatNotifWithArt(bmp: Bitmap) { updateNotif(bmp) }
    internal fun compatPosition(): Long = position.toLong()
    internal fun compatPlay() {
        if (playing) return
        if (mp != null && duration > 0) resume()
        else if (currentSong != null) {
            // 用户主动重新播放：给队列再一次机会
            consecutiveFailures = 0
            playCurrent()
        }
    }
    internal fun compatPause() { if (playing) pause() }
    internal fun compatNext() { next() }
    internal fun compatPrev() { prev() }
    internal fun compatSeek(ms: Int) { seekTo(ms) }
    internal fun compatStop() { stopSelf() }

    // ---------- 杂项 ----------

    /**
     * 焦点监听必须是单例：若每次请求都传新 lambda，切歌时系统会向旧 lambda 发
     * LOSS_TRANSIENT，导致刚 start 的新播放器被立即 pause。
     *
     * 焦点丢失一律暂停并记录"被外界打断"；焦点还回来（GAIN）时自动续播，
     * 这样通话/其它应用播放结束后音乐能自己接着放。
     */
    private val focusListener = AudioManager.OnAudioFocusChangeListener { change ->
        when (change) {
            AudioManager.AUDIOFOCUS_LOSS,
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
            -> handler.post { pauseByFocusLoss() }

            AudioManager.AUDIOFOCUS_GAIN -> handler.post { resumeAfterFocusGain() }
        }
    }

    /** 外界抢走焦点：暂停，并记住这是"被打断"而不是用户主动暂停 */
    private fun pauseByFocusLoss() {
        if (!playing) return
        pause()
        // 必须写在 pause() 之后：pause() 内部会清空该标记
        pausedForFocus = true
    }

    /** 焦点恢复：只有此前是被打断暂停的才自动续播，用户主动暂停保持暂停 */
    private fun resumeAfterFocusGain() {
        if (!pausedForFocus) return
        if (playing) {
            pausedForFocus = false
            return
        }
        if (mp == null || duration <= 0) {
            pausedForFocus = false
            return
        }
        resume()
    }

    private fun requestAudioFocus(): Boolean {
        @Suppress("DEPRECATION")
        return audio.requestAudioFocus(
            focusListener, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN,
        ) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
    }

    @Suppress("DEPRECATION")
    private fun abandonAudioFocus() {
        audio.abandonAudioFocus(focusListener)
    }

    private val noisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) pause()
        }
    }

    private fun registerNoisy() {
        try {
            registerReceiver(noisyReceiver, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY))
        } catch (_: Exception) {}
    }

    // ---- API 19/20 媒体按键（无 MediaSession，改用系统媒体按键广播） ----
    private var mediaButtonPending: PendingIntent? = null

    @Suppress("DEPRECATION")
    private fun registerMediaButtons() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) return
        try {
            val intent = Intent(this, MediaButtonReceiver::class.java)
                .setAction(Intent.ACTION_MEDIA_BUTTON)
            val pi = PendingIntent.getBroadcast(this, 0, intent, PendingIntent.FLAG_UPDATE_CURRENT)
            mediaButtonPending = pi
            audio.registerMediaButtonEventReceiver(pi)
        } catch (_: Exception) {
        }
    }

    @Suppress("DEPRECATION")
    private fun unregisterMediaButtons() {
        val pi = mediaButtonPending ?: return
        mediaButtonPending = null
        try { audio.unregisterMediaButtonEventReceiver(pi) } catch (_: Exception) {}
    }
}
