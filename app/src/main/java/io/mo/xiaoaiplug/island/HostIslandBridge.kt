package io.mo.xiaoaiplug.island

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Bundle
import android.service.notification.StatusBarNotification
import android.util.Log

/**
 * 宿主（超级小爱）自己的焦点通知/超级岛。
 *
 * 模块注入在小爱进程里，所以 `NotificationManager` 看到的是小爱自己的通知，
 * 既能读到它正在显示的岛，也能用同一个 tag/id 把内容替换成我们的。
 *
 * 我们的做法：
 *  - 抓到宿主的岛 → 存一份原始通知
 *  - 把我们的 miui.focus.param / pics / actions 合进去，用原 tag/id 重发
 *  - 结束时去掉合并标记，把原始通知还回去
 */
object HostIslandBridge {

    private const val TAG = "XiaoAiIsland"
    private const val OUR_ID = 23066
    private val HOST_IDS = setOf(2001, 23065)

    private val lock = Any()
    private var tag: String? = null
    private var id: Int = -1
    private var original: Notification? = null
    private var merged: Boolean = false

    fun hostTag(): String? = synchronized(lock) { tag }

    fun hostId(): Int = synchronized(lock) { id }

    fun available(): Boolean = synchronized(lock) { id >= 0 && original != null }

    fun isMerged(): Boolean = synchronized(lock) { merged }

    /** 从小爱当前的活动通知里找最新的岛。找不到就保留上一次的 key。 */
    fun refresh(nm: NotificationManager) {
        val active = try {
            nm.activeNotifications
        } catch (t: Throwable) {
            Log.w(TAG, "read active notifications failed: ${t.message}")
            null
        } ?: return

        var best: StatusBarNotification? = null
        for (sbn in active) {
            val n = sbn.notification ?: continue
            if (!isIsland(sbn.id, n)) continue
            if (sbn.id == 2001 || n.channelId == "float_island_channel") {
                best = sbn
                break
            }
            if (best == null && sbn.id in HOST_IDS) best = sbn
            if (best == null) best = sbn
        }
        if (best == null) {
            Log.i(TAG, "no fresh host island in active list; kept key=${hostId()}")
            return
        }
        synchronized(lock) {
            tag = best.tag
            id = best.id
            original = best.notification?.clone()
            merged = false
        }
        Log.i(TAG, "attach host island: id=${best.id} tag=${best.tag}")
    }

    /**
     * 宿主准备发一条岛通知时调用。
     * 返回 true = 吞掉这条（我们已经在显示自己的合并版本，会立刻重新合并）。
     */
    fun onNotify(tag: String?, id: Int, notification: Notification): Boolean {
        if (!isIsland(id, notification)) return false
        // HyperIsland 正在显示我们的岛：宿主自己的岛刷新直接吞掉，避免两个岛/两个图标
        if (NativeIsland.isHyperShowing()) return true
        synchronized(lock) {
            this.tag = tag
            this.id = id
            original = notification.clone()
            merged = false
        }
        if (NativeIsland.isShowing()) {
            NativeIsland.repost()
            return true
        }
        return false
    }

    /** 把我们的内容合进宿主通知；返回要重发的通知。 */
    fun merge(
        title: String,
        text: String,
        param: String,
        pics: Bundle?,
        actions: Bundle?,
        ongoing: Boolean
    ): Notification? {
        val base = synchronized(lock) { original?.clone() } ?: return null
        val extras = Bundle(base.extras ?: Bundle())
        extras.putString("miui.focus.param", param)
        if (pics != null) extras.putBundle("miui.focus.pics", pics) else extras.remove("miui.focus.pics")
        if (actions != null) extras.putBundle("miui.focus.actions", actions) else extras.remove("miui.focus.actions")
        extras.putBoolean("xiaoaiplug.island.merged", true)
        extras.putCharSequence("android.title", title)
        extras.putCharSequence("android.text", text)
        base.extras = extras
        base.flags = if (ongoing) {
            (base.flags and Notification.FLAG_AUTO_CANCEL.inv()) or Notification.FLAG_ONGOING_EVENT
        } else {
            (base.flags or Notification.FLAG_AUTO_CANCEL) and Notification.FLAG_ONGOING_EVENT.inv()
        }
        synchronized(lock) { merged = true }
        return base
    }

    /** 去掉合并标记，把宿主原来的岛还回去。 */
    fun restore(context: Context) {
        val (t, i, n) = synchronized(lock) { Triple(tag, id, original?.clone()) }
        if (i < 0 || n == null) return
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        try {
            val extras = Bundle(n.extras ?: Bundle())
            extras.remove("xiaoaiplug.island.merged")
            extras.remove("miui.focus.actions")
            n.extras = extras
            if (context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED &&
                nm.areNotificationsEnabled()
            ) {
                nm.notify(t, i, n)
            }
        } catch (t2: Throwable) {
            Log.w(TAG, "restore host island failed: ${t2.message}")
        }
        synchronized(lock) { merged = false }
    }

    fun reset() {
        synchronized(lock) {
            tag = null
            id = -1
            original = null
            merged = false
        }
    }

    private fun isIsland(id: Int, n: Notification): Boolean {
        if (id == OUR_ID) return false
        val extras = n.extras ?: return false
        if (extras.getBoolean("xiaoaiplug.island.merged", false)) return false
        if (id in HOST_IDS) return true
        if (n.channelId == "float_island_channel") return true
        if (!extras.getString("miui.focus.param").isNullOrEmpty()) return true
        return extras.keySet().any { it.startsWith("miui.focus") }
    }
}
