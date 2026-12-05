package com.litemusic

import android.app.Activity
import android.app.Application
import android.os.Bundle
import androidx.appcompat.app.AppCompatDelegate

class App : Application() {

    override fun onCreate() {
        super.onCreate()
        Prefs.init(this)
        AudioCache.init(this)
        ImageLoader.init(this)
        HistoryStore.init(this)
        // API 19/20 通过 AppCompat 解析矢量资源（布局 src、菜单、drawable 引用）
        AppCompatDelegate.setCompatVectorFromResourcesEnabled(true)
        applyTheme()
        // 自定义主题色：Activity 创建时安装自动注入（Factory + 层级监听），
        // 之后所有 XML 控件和动态 addView 的控件都会自动着色，业务代码无需手动调用。
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
                com.litemusic.ui.ThemeInjector.install(activity)
            }

            override fun onActivityStarted(activity: Activity) {}
            override fun onActivityResumed(activity: Activity) {}
            override fun onActivityPaused(activity: Activity) {}
            override fun onActivityStopped(activity: Activity) {}
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
            override fun onActivityDestroyed(activity: Activity) {}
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
