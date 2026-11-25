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
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * 「询问」策略下，工具线程在这里等用户确认执行。
 *
 * 前台：挂在宿主 Activity 上的 AlertDialog，不拉起插件 app、不显示岛；
 * 后台：复用正在显示的超级岛，按钮临时变成「执行 / 取消」。
 */
object ToolConfirmBridge {

    private const val TAG = "XiaoAiProbe"
    private const val TIMEOUT_MS = 35_000L
    private const val DIALOG_TIMEOUT_MS = 30_000L

    private val pending = ConcurrentHashMap<String, CompletableFuture<Boolean>>()
    private val gate = Any()
    @Volatile private var receiver: BroadcastReceiver? = null

    /** 弹确认并阻塞等待。返回 true 才允许执行。 */
    fun ask(context: Context?, command: String): Boolean {
        val ctx = context ?: return false
        ensureReceiver(ctx)
        return synchronized(gate) {
            val id = UUID.randomUUID().toString()
            val decision = CompletableFuture<Boolean>()
            pending[id] = decision
            val activity = if (HostForeground.isVisible()) HostForeground.currentActivity() else null
            val island = if (activity == null) NativeIsland.showConfirm(id, command) else false
            if (activity == null && !island) {
                pending.remove(id)
                Log.w(TAG, "tool confirm UI unavailable; command denied")
                return false
            }
            if (activity != null) {
                showForegroundDialog(activity, command, decision)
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

    /** 前台确认挂在宿主 Activity 上；不会把插件 app 或别的任务带到前台。 */
    private fun showForegroundDialog(
        activity: android.app.Activity,
        command: String,
        decision: CompletableFuture<Boolean>
    ) {
        Handler(Looper.getMainLooper()).post {
            try {
                if (activity.isFinishing) {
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
                val hint = TextView(activity).apply {
                    text = "35 秒内未操作将自动取消"
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    setPadding(dp(24), 0, dp(24), dp(8))
                }
                val body = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(scroll, LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, dp(220)
                    ))
                    addView(hint)
                }
                val dialog = AlertDialog.Builder(activity)
                    .setTitle("执行 shell 命令？")
                    .setView(body)
                    .setPositiveButton("执行") { _, _ -> decision.complete(true) }
                    .setNegativeButton("取消") { _, _ -> decision.complete(false) }
                    .setOnCancelListener { decision.complete(false) }
                    .create()
                val timeout = Runnable {
                    decision.complete(false)
                    if (dialog.isShowing) dialog.dismiss()
                }
                dialog.setOnDismissListener {
                    Handler(Looper.getMainLooper()).removeCallbacks(timeout)
                    decision.complete(false)
                }
                dialog.show()
                Handler(Looper.getMainLooper()).postDelayed(timeout, DIALOG_TIMEOUT_MS)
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
