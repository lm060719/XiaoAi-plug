package io.mo.xiaoaiplug.island

import android.app.Activity
import java.lang.ref.WeakReference

/**
 * 宿主（超级小爱）Activity 的前台状态。
 *
 * 只在宿主进程里由 HookEntry 的 Activity 生命周期 hook 驱动；用来决定：
 *  - 前台时不上岛，执行进度放在聊天卡片里；
 *  - 后台时上岛，用户点岛回来能看到正在执行的卡片；
 *  - 前台确认弹窗挂在宿主 Activity 上，不拉起插件 app。
 */
object HostForeground {

    private val lock = Any()
    private val resumed = LinkedHashMap<Int, WeakReference<Activity>>()

    fun onResume(activity: Activity) = synchronized(lock) {
        resumed[System.identityHashCode(activity)] = WeakReference(activity)
    }

    fun onPause(activity: Activity) = synchronized(lock) {
        resumed.remove(System.identityHashCode(activity))
    }

    fun isVisible(): Boolean = synchronized(lock) {
        resumed.values.any { it.get()?.isFinishing == false }
    }

    fun currentActivity(): Activity? = synchronized(lock) {
        resumed.values.mapNotNull { it.get() }.lastOrNull { !it.isFinishing }
    }
}
