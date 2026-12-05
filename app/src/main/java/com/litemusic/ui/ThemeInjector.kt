package com.litemusic.ui

import android.app.Activity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import com.litemusic.R
import java.util.WeakHashMap

/**
 * 全局运行时主题注入。
 *
 * 旧实现依赖 Activity.onResume 整树遍历 + 各 Adapter/页面手动调用 ThemeAccent.apply，
 * 新增控件一旦忘记调用就会残留默认色。这里改为统一的自动注入：
 * - Activity 创建时递归扫描整棵树，为每个 View 挂接“挂窗后自动着色”监听；
 * - 每个 ViewGroup 挂层级监听，代码 addView / RecyclerView 添加列表项时，
 *   新子树会被递归扫描并自动着色；
 * - 按最近一次主题色去重，同一控件在同一主题下只应用一次。
 *
 * 注意：不能替换 Activity 的 LayoutInflater.Factory —— AppCompat 已在 onCreate
 * 中安装 Factory2，再次 setFactory2 会抛 “A factory has already been set”。
 * 因此这里通过“视图挂接/层级变化”两个入口实现等价效果，不干预 XML inflate 流程。
 *
 * 初始内容树在 install 时同步扫描并着色，避免首帧闪默认色；之后新增的控件
 * 全部走上面的自动路径，无需业务代码再手动调用。
 */
object ThemeInjector {

    /** 每个 Activity 只安装一次；弱引用避免持有已销毁页面 */
    private val installed = WeakHashMap<Activity, Boolean>()

    fun install(activity: Activity) {
        if (installed.containsKey(activity)) return
        installed[activity] = true
        val decor = activity.window?.decorView ?: return
        // 先同步扫描/着色一次，避免首帧闪默认色
        scan(decor)
        // Fragment/异步列表在首次布局后才挂接的子树，再由挂窗/层级监听接管；
        // 这里补一次扫描，保证它们同样被挂上监听。
        decor.post { scan(decor) }
        // TextInputLayout 会在获得焦点时重设光标 Drawable，导致登录框光标回到系统色。
        // 在全局焦点变化后补一次着色，不覆盖各输入框已有的 OnFocusChangeListener。
        decor.viewTreeObserver.addOnGlobalFocusChangeListener { _, newFocus ->
            if (newFocus is EditText) {
                val accent = ThemeAccent.color(newFocus.context)
                ThemeAccent.applyView(newFocus, newFocus.context, accent)
                newFocus.setTag(R.id.tag_theme_accent, accent)
            }
        }
    }

    private fun scan(v: View) {
        hook(v)
        if (v is ViewGroup) {
            for (i in 0 until v.childCount) scan(v.getChildAt(i))
        }
    }

    private fun hook(v: View) {
        if (v.getTag(R.id.tag_theme_hooked) == true) return
        v.setTag(R.id.tag_theme_hooked, true)
        v.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(view: View) = apply(view)
            override fun onViewDetachedFromWindow(view: View) = Unit
        })
        if (v is ViewGroup) {
            // RecyclerView/ViewPager2 等通过 addView 挂载列表项/页面，同样会触发；
            // 该监听只做通知，不参与布局与触摸逻辑。
            v.setOnHierarchyChangeListener(object : ViewGroup.OnHierarchyChangeListener {
                override fun onChildViewAdded(parent: View?, child: View?) {
                    // 子 View 可能在被加入前就已完成 inflate，这里整棵子树补挂
                    if (child != null) scan(child)
                }

                override fun onChildViewRemoved(parent: View?, child: View?) = Unit
            })
        }
        if (v.isAttachedToWindow) apply(v)
    }

    /** 同一控件在同一主题色下只应用一次；主题切换会重建 Activity，新实例自然重新着色 */
    private fun apply(v: View) {
        val accent = ThemeAccent.color(v.context)
        if (v.getTag(R.id.tag_theme_accent) == accent) return
        ThemeAccent.applyView(v, v.context, accent)
        v.setTag(R.id.tag_theme_accent, accent)
    }
}
