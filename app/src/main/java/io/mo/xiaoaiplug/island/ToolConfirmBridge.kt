package io.mo.xiaoaiplug.island

import android.app.AlertDialog
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.util.TypedValue
import android.view.ViewGroup
import android.widget.ScrollView
import android.widget.TextView
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * 「询问」策略下，工具线程在这里等用户确认执行。
 *
 * 前台：挂在宿主 Activity 上的 AlertDialog，不拉起插件 app、不显示岛；
 * 后台：复用正在显示的超级岛，按钮临时变成「查看 / 取消」。
 */
object ToolConfirmBridge {

    private const val TAG = "XiaoAiProbe"
    private const val TIMEOUT_MS = 35_000L
    private class Request(val command: String) {
        val id = UUID.randomUUID().toString()
        val decision = CompletableFuture<Boolean>()
        val shown = AtomicBoolean()
    }

    private val pending = AtomicReference<Request?>()
    private val gate = Any()
    @Volatile private var receiver: BroadcastReceiver? = null

    /** 弹确认并阻塞等待。返回 true 才允许执行。 */
    fun ask(context: Context?, command: String): Boolean {
        val ctx = context ?: return false
        ensureReceiver(ctx)
        return synchronized(gate) {
            if (Thread.currentThread().isInterrupted) return false
            val request = Request(command)
            pending.set(request)
            var island = false
            var timedOut = false
            val allowed = try {
                val activity = HostForeground.currentActivity()
                if (activity != null) {
                    onHostResumed(activity)
                } else {
                    island = NativeIsland.showConfirm(request.id, command)
                    if (!island) return false
                }
                request.decision.get(TIMEOUT_MS, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                false
            } catch (_: TimeoutException) {
                timedOut = true
                false
            } finally {
                pending.compareAndSet(request, null)
                request.decision.complete(false)
            }
            if (island) {
                NativeIsland.endConfirm(
                    when {
                        allowed -> "已允许执行命令"
                        timedOut -> "确认超时，命令未执行"
                        else -> "已取消执行命令"
                    }
                )
            }
            allowed
        }
    }

    fun onHostResumed(activity: android.app.Activity) {
        val request = pending.get() ?: return
        if (!request.shown.compareAndSet(false, true)) return
        showForegroundDialog(activity, request.command, request.decision)
    }

    /** 前台确认挂在宿主 Activity 上；不会把插件 app 或别的任务带到前台。 */
    private fun showForegroundDialog(
        activity: android.app.Activity,
        command: String,
        decision: CompletableFuture<Boolean>
    ) {
        Handler(Looper.getMainLooper()).post {
            try {
                if (decision.isDone || activity.isFinishing || activity.isDestroyed) {
                    decision.complete(false)
                    return@post
                }
                val density = activity.resources.displayMetrics.density
                fun dp(value: Int) = (value * density).toInt()
                val commandView = TextView(activity).apply {
                    text = command
                    typeface = Typeface.MONOSPACE
                    setTextIsSelectable(true)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                    setPadding(dp(20), dp(8), dp(20), dp(8))
                }
                val scroll = ScrollView(activity).apply {
                    addView(commandView, ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ))
                }
                val dialog = AlertDialog.Builder(activity)
                    .setTitle("执行 shell 命令？")
                    .setView(scroll)
                    .setPositiveButton("执行") { _, _ -> decision.complete(true) }
                    .setNegativeButton("取消") { _, _ -> decision.complete(false) }
                    .setOnCancelListener { decision.complete(false) }
                    .create()
                dialog.setOnDismissListener { decision.complete(false) }
                dialog.show()
                decision.whenComplete { _, _ ->
                    Handler(Looper.getMainLooper()).post {
                        if (dialog.isShowing) dialog.dismiss()
                    }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "foreground confirm dialog failed: $t")
                decision.complete(false)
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
                    if (intent?.action != ToolConfirmIntents.ACTION_RESULT_LOCAL) return
                    val id = intent.getStringExtra(ToolConfirmIntents.KEY_ID) ?: return
                    pending.get()?.takeIf { it.id == id }?.decision?.complete(false)
                }
            }
            try {
                // 岛按钮的 PendingIntent 由宿主进程创建，进程内接收即可；
                // 只接收取消请求。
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
