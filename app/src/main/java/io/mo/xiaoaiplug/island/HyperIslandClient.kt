package io.mo.xiaoaiplug.island

import android.app.BroadcastOptions
import android.app.Notification
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Bundle
import android.os.Parcelable
import android.util.Log
import android.widget.RemoteViews

/**
 * 借助 HyperIsland（io.github.hyperisland）的岛分发 API 上岛。
 *
 * HyperIsland 在 SystemUI 里注册了 `ACTION_SHOW_ISLAND` 接收器，并用它自己的模板渲染岛；
 * 我们只需要把 [IslandRequest] 的字段按它 `toBundle()` 的格式发过去。
 *
 * 发送方权限：HyperIsland 用 signature 级 `SEND_ISLAND` 校验发送 UID。
 * 本模块不是同一个签名，所以在 SystemUI 里 hook 了 ContextImpl.checkPermission，
 * 只对「超级小爱 / 本模块」这两个 UID 放行这一条权限（见 HookEntry.hookHyperIslandTrust）。
 */
object HyperIslandClient {

    private const val TAG = "XiaoAiIsland"
    private const val ACTION_SHOW = "io.github.hyperisland.ACTION_SHOW_ISLAND"
    private const val ACTION_CANCEL = "io.github.hyperisland.ACTION_CANCEL_ISLAND"
    private const val NOTIF_ID = 23066

    fun available(context: Context): Boolean = try {
        context.packageManager.getPackageInfo(IslandIntents.HYPER_PACKAGE, 0)
        true
    } catch (_: Throwable) {
        false
    }

    fun post(
        context: Context,
        title: String,
        content: String,
        ongoing: Boolean,
        actions: List<Notification.Action>,
        expand: RemoteViews? = null,
        clearBeforePost: Boolean = true
    ): Boolean {
        if (!available(context)) return false
        val icon = try {
            Icon.createWithResource(context, context.applicationInfo.icon)
        } catch (_: Throwable) {
            null
        }
        val actionArray = arrayOfNulls<Parcelable>(actions.size)
        actions.forEachIndexed { index, action -> actionArray[index] = action }
        val bundle = Bundle().apply {
            putString("title", title)
            putString("content", content)
            if (icon != null) putParcelable("icon", icon)
            putInt("notifId", NOTIF_ID)
            // 岛自己的超时；任务运行中用大值，结束时用短值
            putInt("timeoutSecs", if (ongoing) 600 else 5)
            putBoolean("firstFloat", true)
            putBoolean("enableFloat", true)
            putBoolean("showNotification", false)
            putBoolean("preserveStatusBarSmallIcon", false)
            putBoolean("isOngoing", ongoing)
            putBoolean("showIslandIcon", true)
            // clearBeforePost=true 会先 cancel 再 notify，岛上表现就是消失重弹；
            // 后续状态更新必须原地刷新，只有开始/收尾才清旧状态。
            putBoolean("clearBeforePost", clearBeforePost)
            putBoolean("islandOnly", true)
            putBoolean("updatable", true)
            putBoolean("islandEnabled", true)
            putBoolean("bypassSceneBehavior", true)
            putString("sourcePackage", IslandIntents.HOST_PACKAGE)
            putString("sourceChannelId", "xiaoai_island")
            putInt("notificationVisibility", 1)
            putBoolean("notificationOnlyAlertOnce", true)
            putBoolean("notificationSilent", true)
            putString("focusTitle", title)
            putString("focusContent", content)
            putParcelable("contentIntent", HostLauncher.pendingIntent(context))
            // 必须给展开视图：只发文字时 HyperIsland 会退回旧版模板，岛不能展开。
            if (expand != null) putParcelable("focusIslandExpandRemoteViews", expand)
            if (actionArray.isNotEmpty()) putParcelableArray("actions", actionArray)
        }
        val intent = Intent(ACTION_SHOW)
            .setPackage(IslandIntents.SYSTEMUI_PACKAGE)
            .putExtras(bundle)
        val ok = send(context, intent)
        Log.i(TAG, "hyper island post: $title / $content expand=${expand != null} ok=$ok")
        return ok
    }

    fun cancel(context: Context) {
        val intent = Intent(ACTION_CANCEL)
            .setPackage(IslandIntents.SYSTEMUI_PACKAGE)
            .putExtra("notif_id", NOTIF_ID)
        send(context, intent)
    }

    private fun send(context: Context, intent: Intent): Boolean = try {
        if (Build.VERSION.SDK_INT >= 34) {
            val options = BroadcastOptions.makeBasic().apply { setShareIdentityEnabled(true) }.toBundle()
            context.sendBroadcast(intent, null, options)
        } else {
            context.sendBroadcast(intent)
        }
        true
    } catch (t: Throwable) {
        Log.w(TAG, "hyper island broadcast failed: ${t.message}")
        false
    }
}
