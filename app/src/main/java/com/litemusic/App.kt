package com.litemusic

import android.app.Activity
import android.app.Application
import android.os.Bundle
import androidx.appcompat.app.AppCompatDelegate

class App : Application() {

    /** 每个 Activity 最近一次应用的主题色：内容布局在 onCreate 后才完成，首次 resume 着色可覆盖整树 */
    private val themedAccent = java.util.WeakHashMap<Activity, Int>()

    override fun onCreate() {
        super.onCreate()
        Prefs.init(this)
        AudioCache.init(this)
        ImageLoader.init(this)
        HistoryStore.init(this)
        // API 19/20 通过 AppCompat 解析矢量资源（布局 src、菜单、drawable 引用）
        AppCompatDelegate.setCompatVectorFromResourcesEnabled(true)
        applyTheme()
        // 自定义主题色：首次 resume 时统一着色（覆盖 XML 主题无法运行时修改的限制）
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}

            override fun onActivityResumed(activity: Activity) {
                val decor = activity.window?.decorView ?: return
                val accent = com.litemusic.ui.ThemeAccent.color(activity)
                // 同色不重复遍历；主题变更会重建 Activity，新的实例会重新着色
                if (themedAccent[activity] == accent) return
                themedAccent[activity] = accent
                com.litemusic.ui.ThemeAccent.apply(decor, activity)
            }

            override fun onActivityStarted(activity: Activity) {}
            override fun onActivityPaused(activity: Activity) {}
            override fun onActivityStopped(activity: Activity) {}
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
            override fun onActivityDestroyed(activity: Activity) {
                themedAccent.remove(activity)
            }
        })
    }

    companion object {
        fun applyTheme() {
            AppCompatDelegate.setDefaultNightMode(
                when (Prefs.themeMode) {
                    1 -> AppCompatDelegate.MODE_NIGHT_NO
                    2 -> AppCompatDelegate.MODE_NIGHT_YES
                    else -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
                }
            )
        }
    }
}
