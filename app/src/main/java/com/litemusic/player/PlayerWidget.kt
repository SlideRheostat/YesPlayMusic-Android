package com.litemusic.player

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.os.Build
import android.view.View
import android.widget.RemoteViews
import androidx.appcompat.content.res.AppCompatResources
import androidx.core.graphics.drawable.DrawableCompat
import com.litemusic.CoverPalette
import com.litemusic.ImageLoader
import com.litemusic.Prefs
import com.litemusic.R
import com.litemusic.Song
import com.litemusic.ui.LikedStore
import com.litemusic.ui.PlayerActivity
import org.json.JSONObject
import kotlin.math.sqrt

/**
 * 播放器小组件的视图构建与刷新。
 *
 * 图标不使用矢量资源的 android:src：小组件由桌面进程 inflate，API 19/20 的桌面
 * 不认识 VectorDrawable。这里统一把矢量图渲染成位图后通过 RemoteViews 下发。
 */
object PlayerWidget {

    /** 封面边长（dp），与 widget_player.xml 中的封面容器保持一致 */
    private const val COVER_DP = 90

    /** 当前卡片尺寸固定的图标像素缓存，避免每次播放状态变化都重新渲染 */
    private val icons = HashMap<String, Bitmap>()

    /** 封面 URL → 取色结果（与私人 FM 共用 CoverPalette） */
    private val paletteCache = HashMap<String, Int>()

    /** 封面 URL + 目标尺寸 → 圆角渐变位图；播放/暂停切换时直接复用 */
    private val gradientCache = HashMap<String, Bitmap>()

    /** 单张渐变位图的像素上限，避免与封面位图同批下发时超过 Binder 事务大小限制 */
    private const val MAX_GRADIENT_PIXELS = 80_000

    /** 播放状态/歌曲变化时刷新全部小组件实例 */
    fun update(ctx: Context) {
        val app = ctx.applicationContext
        val ids = widgetIds(app)
        if (ids.isEmpty()) return

        val svc = PlayerService.instance
        val song = svc?.currentSong ?: lastSong()
        val playing = svc?.playing == true
        val liked = song != null && LikedStore.contains(song.id)
        val size = widgetSize(app, ids)

        val views = RemoteViews(app.packageName, R.layout.widget_player)
        views.setTextViewText(R.id.widget_title, song?.name ?: app.getString(R.string.app_name))
        views.setTextViewText(
            R.id.widget_artist,
            song?.artists?.takeIf { it.isNotEmpty() } ?: app.getString(R.string.widget_tap_hint),
        )

        val px = dp(app, 40)
        views.setImageViewBitmap(R.id.widget_prev, icon(app, R.drawable.ic_prev, px))
        views.setImageViewBitmap(
            R.id.widget_play,
            icon(app, if (playing) R.drawable.ic_pause else R.drawable.ic_play, px),
        )
        views.setImageViewBitmap(R.id.widget_next, icon(app, R.drawable.ic_next, px))
        views.setImageViewBitmap(
            R.id.widget_like,
            icon(app, if (liked) R.drawable.ic_heart_filled else R.drawable.ic_heart, px),
        )

        // 同曲同尺寸的渐变已缓存时直接带上，避免每次播放/暂停都先闪一下深色底
        val cachedBg = song?.cover?.let { gradientCache[gradientKey(it, size)] }
        if (cachedBg != null) {
            views.setImageViewBitmap(R.id.widget_bg, cachedBg)
            views.setViewVisibility(R.id.widget_bg, View.VISIBLE)
        } else {
            views.setViewVisibility(R.id.widget_bg, View.GONE)
        }

        views.setOnClickPendingIntent(R.id.widget_root, openPlayer(app))
        views.setOnClickPendingIntent(R.id.widget_prev, action(app, PlayerService.ACTION_PREV, 1))
        views.setOnClickPendingIntent(R.id.widget_play, action(app, PlayerService.ACTION_PLAY, 2))
        views.setOnClickPendingIntent(R.id.widget_next, action(app, PlayerService.ACTION_NEXT, 3))
        views.setOnClickPendingIntent(R.id.widget_like, action(app, PlayerService.ACTION_LIKE, 4))

        AppWidgetManager.getInstance(app).updateAppWidget(ids, views)
        loadCover(app, song, size)
    }

    private fun widgetIds(ctx: Context): IntArray =
        AppWidgetManager.getInstance(ctx)
            .getAppWidgetIds(ComponentName(ctx, PlayerWidgetProvider::class.java))

    /** 小组件实际尺寸（px）：取所有实例的最大值，渐变用 fitXY 随之缩放 */
    private fun widgetSize(ctx: Context, ids: IntArray): Pair<Int, Int> {
        val mgr = AppWidgetManager.getInstance(ctx)
        var w = 0
        var h = 0
        for (id in ids) {
            val o = mgr.getAppWidgetOptions(id)
            w = maxOf(w, o.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH))
            h = maxOf(h, o.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT))
        }
        if (w <= 0) w = 250
        if (h <= 0) h = 110
        val density = ctx.resources.displayMetrics.density
        return (w * density).toInt().coerceAtLeast(1) to
            (h * density).toInt().coerceAtLeast(1)
    }

    private fun gradientKey(url: String, size: Pair<Int, Int>): String =
        "$url-${size.first}x${size.second}"

    /** 异步取封面；同一张封面用 CoverPalette 取色后生成整卡圆角渐变 */
    private fun loadCover(ctx: Context, song: Song?, size: Pair<Int, Int>) {
        val ids = widgetIds(ctx)
        if (ids.isEmpty()) return
        if (song == null) {
            showPlaceholder(ctx, ids)
            return
        }
        val url = song.cover
        if (url.isNullOrEmpty()) {
            showPlaceholder(ctx, ids)
            return
        }

        // 1) 已有同尺寸渐变：直接应用
        gradientCache[gradientKey(url, size)]?.let {
            applyBackground(ctx, ids, it)
            return
        }
        // 2) 已有取色结果：只重绘当前尺寸的渐变
        paletteCache[url]?.let { base ->
            applyPalette(ctx, ids, url, base, size)
            return
        }

        val coverPx = minOf(dp(ctx, COVER_DP), 320)
        val expectedId = song.id
        ImageLoader.bitmap(url, coverPx) { bmp ->
            val current = PlayerService.instance?.currentSong?.id ?: lastSong()?.id ?: -1L
            if (current != expectedId) return@bitmap
            val views = RemoteViews(ctx.packageName, R.layout.widget_player)
            if (bmp == null) {
                // 封面加载失败时回落到音符占位，避免底盘一直空着
                views.setImageViewBitmap(
                    R.id.widget_cover,
                    icon(ctx, R.drawable.ic_music_note, dp(ctx, 40), 0x59FFFFFF),
                )
                views.setViewVisibility(R.id.widget_bg, View.GONE)
                AppWidgetManager.getInstance(ctx).partiallyUpdateAppWidget(ids, views)
                return@bitmap
            }
            // 不超过实际解出的图片尺寸，避免低密度设备上把小图放大发虚
            val coverSize = minOf(coverPx, minOf(bmp.width, bmp.height)).coerceAtLeast(1)
            views.setImageViewBitmap(R.id.widget_cover, rounded(bmp, coverSize))
            val base = extractPalette(bmp)
            if (base != null) {
                if (paletteCache.size > 64) paletteCache.clear()
                paletteCache[url] = base
                val gradient = gradientBitmap(ctx, base, size.first, size.second)
                if (gradientCache.size >= 4) gradientCache.clear()
                gradientCache[gradientKey(url, size)] = gradient
                views.setImageViewBitmap(R.id.widget_bg, gradient)
                views.setViewVisibility(R.id.widget_bg, View.VISIBLE)
            } else {
                views.setViewVisibility(R.id.widget_bg, View.GONE)
            }
            AppWidgetManager.getInstance(ctx).partiallyUpdateAppWidget(ids, views)
        }
    }

    /** 与私人 FM 完全同源的取色入口 */
    private fun extractPalette(src: Bitmap): Int? {
        if (src.width <= 0 || src.height <= 0) return null
        val scaled = Bitmap.createScaledBitmap(src, 32, 32, false)
        val pixels = IntArray(32 * 32)
        scaled.getPixels(pixels, 0, 32, 0, 0, 32, 32)
        if (scaled !== src) scaled.recycle()
        return CoverPalette.extract(pixels, 32, 32)
    }

    private fun applyPalette(ctx: Context, ids: IntArray, url: String, base: Int, size: Pair<Int, Int>) {
        val gradient = gradientBitmap(ctx, base, size.first, size.second)
        if (gradientCache.size >= 4) gradientCache.clear()
        gradientCache[gradientKey(url, size)] = gradient
        applyBackground(ctx, ids, gradient)
    }

    private fun applyBackground(ctx: Context, ids: IntArray, bmp: Bitmap) {
        val views = RemoteViews(ctx.packageName, R.layout.widget_player)
        views.setImageViewBitmap(R.id.widget_bg, bmp)
        views.setViewVisibility(R.id.widget_bg, View.VISIBLE)
        AppWidgetManager.getInstance(ctx).partiallyUpdateAppWidget(ids, views)
    }

    private fun hideBackground(ctx: Context, ids: IntArray) {
        val views = RemoteViews(ctx.packageName, R.layout.widget_player)
        views.setViewVisibility(R.id.widget_bg, View.GONE)
        AppWidgetManager.getInstance(ctx).partiallyUpdateAppWidget(ids, views)
    }

    /** 无歌曲/无封面：音符占位 + 隐藏取色层（露出原深色圆角底） */
    private fun showPlaceholder(ctx: Context, ids: IntArray) {
        val views = RemoteViews(ctx.packageName, R.layout.widget_player)
        views.setImageViewBitmap(
            R.id.widget_cover,
            icon(ctx, R.drawable.ic_music_note, dp(ctx, 40), 0x59FFFFFF),
        )
        views.setViewVisibility(R.id.widget_bg, View.GONE)
        AppWidgetManager.getInstance(ctx).partiallyUpdateAppWidget(ids, views)
    }

    /** 左上偏亮、右下偏暗的圆角渐变；尺寸超限时等比缩小，控制 Binder 事务体积 */
    private fun gradientBitmap(ctx: Context, base: Int, widthPx: Int, heightPx: Int): Bitmap {
        val density = ctx.resources.displayMetrics.density
        val scale = minOf(
            1f,
            sqrt(MAX_GRADIENT_PIXELS.toFloat() / (widthPx * heightPx).coerceAtLeast(1)),
        )
        val w = (widthPx * scale).toInt().coerceAtLeast(1)
        val h = (heightPx * scale).toInt().coerceAtLeast(1)
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        val colors = CoverPalette.gradientColors(base)
        paint.shader = LinearGradient(
            0f, 0f, w.toFloat(), h.toFloat(), colors[0], colors[1], Shader.TileMode.CLAMP
        )
        val radius = 18f * density * scale
        canvas.drawRoundRect(0f, 0f, w.toFloat(), h.toFloat(), radius, radius, paint)
        return out
    }

    /** 把矢量图标渲染为指定尺寸、指定颜色的位图 */
    private fun icon(ctx: Context, res: Int, size: Int, color: Int = Color.WHITE): Bitmap {
        val px = size.coerceAtMost(120)
        val key = "$res-$px-$color"
        icons[key]?.let { return it }
        val bmp = Bitmap.createBitmap(px, px, Bitmap.Config.ARGB_8888)
        // 个别 ROM 的矢量解析可能失败：单个图标失败时保留透明的占位位图，
        // 不能让整个小组件因此无法下发
        try {
            val d = AppCompatResources.getDrawable(ctx, res)?.mutate()
            if (d != null) {
                val wrapped = DrawableCompat.wrap(d)
                DrawableCompat.setTint(wrapped, color)
                wrapped.setBounds(0, 0, px, px)
                wrapped.draw(Canvas(bmp))
            }
        } catch (_: Throwable) {
        }
        icons[key] = bmp
        return bmp
    }

    /** 方形封面居中裁切后画成圆角矩形，圆角比例与底盘背景保持一致 */
    private fun rounded(src: Bitmap, size: Int): Bitmap {
        val scaled = Bitmap.createScaledBitmap(src, size, size, true)
        val out = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = BitmapShader(scaled, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
        }
        val r = size * 0.18f
        canvas.drawRoundRect(0f, 0f, size.toFloat(), size.toFloat(), r, r, paint)
        return out
    }

    private fun openPlayer(ctx: Context): PendingIntent {
        val i = Intent(ctx, PlayerActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        return PendingIntent.getActivity(ctx, 101, i, piFlags())
    }

    private fun action(ctx: Context, action: String, code: Int): PendingIntent {
        val i = Intent(ctx, PlayerWidgetProvider::class.java).setAction(action)
        return PendingIntent.getBroadcast(ctx, code, i, piFlags())
    }

    private fun piFlags(): Int {
        var flags = PendingIntent.FLAG_UPDATE_CURRENT
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            flags = flags or PendingIntent.FLAG_IMMUTABLE
        }
        return flags
    }

    private fun dp(ctx: Context, v: Int): Int =
        (v * ctx.resources.displayMetrics.density).toInt().coerceAtLeast(1)

    /**
     * 服务未运行时从播放会话快照还原当前歌曲信息，让小组件仍能展示上次播放的歌。
     * 快照里的 artists 是字符串（不是接口的数组结构），因此不能直接用 Parser。
     */
    private fun lastSong(): Song? {
        val raw = Prefs.session
        if (raw.isEmpty()) return null
        return try {
            val o = JSONObject(raw)
            val arr = o.optJSONArray("songs") ?: return null
            if (arr.length() == 0) return null
            val idx = o.optInt("index", 0).coerceIn(0, arr.length() - 1)
            val s = arr.optJSONObject(idx) ?: return null
            val id = s.optLong("id")
            if (id <= 0) return null
            Song(
                id = id,
                name = s.optString("name"),
                artists = s.optString("artists"),
                artistId = s.optLong("artistId"),
                album = s.optString("album"),
                albumId = s.optLong("albumId"),
                duration = s.optLong("duration"),
                cover = s.optString("cover").takeIf { it.isNotEmpty() },
                fee = s.optInt("fee"),
                offline = s.optBoolean("offline"),
            )
        } catch (_: Exception) {
            null
        }
    }
}
