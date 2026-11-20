package io.mo.xiaoaiplug.island

import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.util.Log

/** 点岛时回到超级小爱。入口在宿主包里，所以只在注入到小爱进程后使用。 */
object HostLauncher {

    private const val TAG = "XiaoAiIsland"
    private const val REQUEST_CODE = 6656
    private const val ROUTER_ACTIVITY = "com.xiaomi.voiceassistant.LaunchHomeRouterActivity"

    @Volatile
    private var cached: Intent? = null
    @Volatile
    private var lastProbe: String = "未探测"

    fun pendingIntent(context: Context): PendingIntent? {
        val intent = resolve(context) ?: return null
        return try {
            PendingIntent.getActivity(
                context,
                REQUEST_CODE,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        } catch (t: Throwable) {
            Log.w(TAG, "build host pending intent failed: ${t.message}")
            null
        }
    }

    fun describe(): String = lastProbe

    private fun resolve(context: Context): Intent? {
        cached?.let { return it }
        val app = context.applicationContext ?: context
        val pm = app.packageManager
        val pkg = app.packageName

        // 最常见的出口：宿主自己的启动 Activity
        val launch = try {
            pm.getLaunchIntentForPackage(pkg)
        } catch (_: Throwable) {
            null
        }
        if (launch != null) {
            return remember(Intent(launch).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), "launcher")
        }

        // 小爱自己的路由页（部分版本没有 launcher intent）
        if (isExported(pm, pkg, ROUTER_ACTIVITY)) {
            return remember(
                Intent().setComponent(ComponentName(pkg, ROUTER_ACTIVITY))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                ROUTER_ACTIVITY
            )
        }

        // 最后试语音助手/语音入口
        for (action in listOf(Intent.ACTION_ASSIST, Intent.ACTION_VOICE_COMMAND)) {
            val intent = Intent(action)
                .addCategory(Intent.CATEGORY_DEFAULT)
                .setPackage(pkg)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (try {
                    pm.resolveActivity(intent, 0) != null
                } catch (_: Throwable) {
                    false
                }
            ) {
                return remember(intent, action)
            }
        }

        lastProbe = "未找到宿主入口（点岛不会跳转）"
        Log.w(TAG, "no host entry resolved for $pkg")
        return null
    }

    private fun isExported(pm: PackageManager, pkg: String, activity: String): Boolean = try {
        pm.getActivityInfo(ComponentName(pkg, activity), 0).exported
    } catch (_: Throwable) {
        false
    }

    private fun remember(intent: Intent, how: String): Intent {
        cached = intent
        lastProbe = "已锁定 · $how"
        Log.i(TAG, "host entry: $how")
        return intent
    }
}
