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
 * 「询问」策略下，工具线程在这里等用户在卡片上点「执行 / 取消」。
 *
 * 卡片是模块进程里的 [ToolConfirmActivity]；结果通过模块签名权限广播回到宿主进程。
 * 同一时间只允许一张确认卡，避免一轮多个命令叠在一起。
 */
object ToolConfirmBridge {

    private const val TAG = "XiaoAiProbe"
    private const val TIMEOUT_MS = 35_000L

    private val pending = ConcurrentHashMap<String, CompletableFuture<Boolean>>()
    private val gate = Any()
    @Volatile private var receiver: BroadcastReceiver? = null

    /** 在宿主进程里弹卡片并阻塞等待。返回 true 才允许执行。 */
    fun ask(context: Context?, command: String): Boolean {
        val ctx = context ?: return false
        ensureReceiver(ctx)
        return synchronized(gate) {
            val id = UUID.randomUUID().toString()
            val decision = CompletableFuture<Boolean>()
            pending[id] = decision
            val intent = Intent()
                .setClassName(IslandIntents.SELF_PACKAGE, ToolConfirmIntents.ACTIVITY)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                .putExtra(ToolConfirmIntents.KEY_ID, id)
                .putExtra(ToolConfirmIntents.KEY_COMMAND, command)
            try {
                ctx.startActivity(intent)
            } catch (t: Throwable) {
                pending.remove(id)
                Log.w(TAG, "tool confirm card failed: $t")
                return false
            }
            try {
                decision.get(TIMEOUT_MS, TimeUnit.MILLISECONDS)
            } catch (t: Throwable) {
                Log.w(TAG, "tool confirm timed out: $command")
                false
            } finally {
                pending.remove(id)
            }
        }
    }

    private fun ensureReceiver(context: Context) {
        if (receiver != null) return
        synchronized(this) {
            if (receiver != null) return
            val app = context.applicationContext
            val current = object : BroadcastReceiver() {
                override fun onReceive(c: Context?, intent: Intent?) {
                    if (intent?.action != ToolConfirmIntents.ACTION_RESULT) return
                    val id = intent.getStringExtra(ToolConfirmIntents.KEY_ID) ?: return
                    val allow = intent.getBooleanExtra(ToolConfirmIntents.KEY_ALLOW, false)
                    pending.remove(id)?.complete(allow)
                }
            }
            try {
                // 只有持有模块签名权限的本模块进程能回传结果，别的应用伪造不了「执行」。
                app.registerReceiver(
                    current,
                    IntentFilter(ToolConfirmIntents.ACTION_RESULT),
                    IslandIntents.PERMISSION_INJECT,
                    null,
                    Context.RECEIVER_EXPORTED
                )
                receiver = current
                Log.i(TAG, "tool confirm receiver registered")
            } catch (t: Throwable) {
                Log.w(TAG, "tool confirm receiver failed: ${t.message}")
            }
        }
    }
}
