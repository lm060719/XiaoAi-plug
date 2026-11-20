package io.mo.xiaoaiplug.island

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.util.Log
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * 「询问」策略下，工具线程在这里等用户在超级岛上点「执行 / 取消」。
 *
 * 确认界面直接复用正在显示的超级岛，不拉起任何 Activity，所以不会把插件 app 带到前台。
 * 岛上的按钮是宿主进程自己创建的 PendingIntent，通过进程内广播回传。
 */
object ToolConfirmBridge {

    private const val TAG = "XiaoAiProbe"
    private const val TIMEOUT_MS = 35_000L

    private val pending = ConcurrentHashMap<String, CompletableFuture<Boolean>>()
    private val gate = Any()
    @Volatile private var receiver: BroadcastReceiver? = null

    /** 在岛上弹确认并阻塞等待。返回 true 才允许执行。 */
    fun ask(context: Context?, command: String): Boolean {
        val ctx = context ?: return false
        ensureReceiver(ctx)
        return synchronized(gate) {
            val id = UUID.randomUUID().toString()
            val decision = CompletableFuture<Boolean>()
            pending[id] = decision
            if (!NativeIsland.showConfirm(id, command)) {
                pending.remove(id)
                Log.w(TAG, "island confirm unavailable; command denied")
                return false
            }
            var timedOut = false
            val allowed = try {
                decision.get(TIMEOUT_MS, TimeUnit.MILLISECONDS)
            } catch (t: Throwable) {
                timedOut = true
                Log.w(TAG, "tool confirm timed out: $command")
                false
            } finally {
                pending.remove(id)
            }
            NativeIsland.endConfirm(
                when {
                    allowed -> "已允许执行命令"
                    timedOut -> "确认超时，命令未执行"
                    else -> "已取消执行命令"
                }
            )
            allowed
        }
    }

    private fun ensureReceiver(context: Context) {
        if (receiver != null) return
        synchronized(this) {
            if (receiver != null) return
            val app = context.applicationContext
            val current = object : BroadcastReceiver() {
                override fun onReceive(c: Context?, intent: Intent?) {
                    if (intent?.action != ToolConfirmIntents.ACTION_RESULT_LOCAL) return
                    val id = intent.getStringExtra(ToolConfirmIntents.KEY_ID) ?: return
                    val allow = intent.getBooleanExtra(ToolConfirmIntents.KEY_ALLOW, false)
                    pending.remove(id)?.complete(allow)
                }
            }
            try {
                // 岛按钮的 PendingIntent 由宿主进程创建，进程内接收即可；
                // 不对外导出，别的应用伪造不了「执行」。
                app.registerReceiver(
                    current,
                    IntentFilter(ToolConfirmIntents.ACTION_RESULT_LOCAL),
                    Context.RECEIVER_NOT_EXPORTED
                )
                receiver = current
                Log.i(TAG, "tool confirm receiver registered")
            } catch (t: Throwable) {
                Log.w(TAG, "tool confirm receiver failed: ${t.message}")
            }
        }
    }
}
