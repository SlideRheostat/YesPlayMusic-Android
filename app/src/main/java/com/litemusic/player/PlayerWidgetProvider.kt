package com.litemusic.player

import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.Context
import android.content.Intent

/**
 * 播放器小组件的广播入口。
 *
 * APPWIDGET_* 交给 AppWidgetProvider 处理；控制按钮通过独立广播进入，
 * 再由 [PlayerService.startWithAction] 以前台服务方式拉起播放服务，
 * 避免桌面进程直接 startService 触发 Android 8+ 的后台限制。
 */
class PlayerWidgetProvider : AppWidgetProvider() {

    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray,
    ) {
        // 系统回调边界：任何绘制/解析异常都不能让桌面判定小组件加载失败
        try {
            PlayerWidget.update(context)
        } catch (_: Throwable) {
        }
    }

    override fun onEnabled(context: Context) {
        try {
            PlayerWidget.update(context)
        } catch (_: Throwable) {
        }
    }

    /** 拉伸/缩小后按新尺寸重新生成取色渐变，避免圆角与像素比例失真 */
    override fun onAppWidgetOptionsChanged(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetId: Int,
        newOptions: android.os.Bundle,
    ) {
        try {
            PlayerWidget.update(context)
        } catch (_: Throwable) {
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            PlayerService.ACTION_PREV,
            PlayerService.ACTION_PLAY,
            PlayerService.ACTION_PAUSE,
            PlayerService.ACTION_RESUME,
            PlayerService.ACTION_NEXT,
            PlayerService.ACTION_LIKE -> PlayerService.startWithAction(context, intent.action!!)

            else -> super.onReceive(context, intent)
        }
    }
}
