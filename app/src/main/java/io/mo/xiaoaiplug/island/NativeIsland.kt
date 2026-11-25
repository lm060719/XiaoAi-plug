package io.mo.xiaoaiplug.island

import android.app.Notification
import android.app.PendingIntent
import android.app.RemoteInput
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.drawable.Icon
import android.util.Log
import android.widget.RemoteViews
import java.util.concurrent.atomic.AtomicLong

/**
 * 超级岛。
 *
 * 只走 HyperIsland：装了 HyperIsland 就用它的岛渲染器（收起态是它自己的 tiny 布局，
 * 展开态是我们提供的 [IslandExpandView]）；没装/关掉时**不再退回宿主焦点通知**，
 * 直接不上岛，避免出现两套外观不一致、还不能展开的自绘岛。
 *
 * 岛内操作：
 *  - 停止：action_1 / 展开视图「停止」→ 广播 → 取消当前 AI 任务
 *  - 引导：action_2 / 展开视图「引导」→ 打开紧凑输入框 →
 *    带签名权限的广播回宿主进程 → AI 循环下一轮注入引导要求
 */
object NativeIsland {

    private const val TAG = "XiaoAiIsland"
    private const val TITLE_RUNNING = "小爱正在执行"
    private const val DEFAULT_CONTENT = "正在理解你的问题…"
    private const val MIN_PROGRESS_ROUND = 3
    private const val HYPER_LINGER_MS = 5_000L
    private const val MAX_HISTORY = 6

    private const val REQ_STOP = 2
    private const val REQ_SUPPLEMENT = 3
    private const val REQ_CONFIRM_ALLOW = 4
    private const val REQ_CONFIRM_DENY = 5

    private val lock = Any()
    private val generation = AtomicLong(0)

    @Volatile
    private var enabled: Boolean = true
    @Volatile
    private var hyperMode: Boolean = false
    @Volatile
    private var hyperLinger: Boolean = false
    @Volatile
    private var showing: Boolean = false
    /** 当前有 AI 任务需要显示进度；前台时 wanted=true 但不上岛。 */
    @Volatile
    private var wanted: Boolean = false
    /** 岛上正在等用户确认执行命令；期间普通状态更新不覆盖确认界面。 */
    @Volatile
    private var confirming: Boolean = false
    @Volatile
    private var appContext: Context? = null
    @Volatile
    private var activeGen: Long = 0

    private var lastTitle: String = ""
    private var lastContent: String = ""
    private var lastProgress: Int = -1
    /** 展开态滚动显示最近几步；收起态只显示最新一行。 */
    private val history = ArrayList<String>()

    @Volatile
    private var stopCallback: (() -> Unit)? = null
    @Volatile
    private var supplementCallback: ((String) -> Unit)? = null
    @Volatile
    private var actionsEnabled: Boolean = false
    private var stopReceiver: BroadcastReceiver? = null
    private var supplementReceiver: BroadcastReceiver? = null

    fun applyEnabled(on: Boolean) {
        enabled = on
        if (!on) hide()
    }

    fun isShowing(): Boolean = showing

    /** 当前是不是 HyperIsland 在显示；宿主自己的岛通知据此被吞掉，避免两个岛。 */
    fun isHyperShowing(): Boolean = (showing && hyperMode) || hyperLinger

    fun begin(
        context: Context,
        title: String = TITLE_RUNNING,
        content: String = DEFAULT_CONTENT,
        onStop: (() -> Unit)? = null,
        onSupplement: ((String) -> Unit)? = null
    ): Boolean {
        if (!enabled) return false
        val app = context.applicationContext ?: return false
        appContext = app
        wanted = true
        stopCallback = onStop
        supplementCallback = onSupplement
        actionsEnabled = onStop != null || onSupplement != null
        hyperLinger = false
        confirming = false
        hyperMode = HyperIslandClient.available(app)
        if (!hyperMode) {
            Log.w(TAG, "HyperIsland unavailable/disabled; island skipped (no fallback)")
            showing = false
            unregisterActions()
            return false
        }
        if (actionsEnabled) registerActions(app)
        activeGen = generation.incrementAndGet()
        synchronized(lock) {
            showing = false
            lastTitle = title
            lastContent = content
            lastProgress = -1
            history.clear()
            history.add(content)
        }
        if (HostForeground.isVisible()) {
            Log.i(TAG, "host foreground; island deferred until background")
            return false
        }
        val ok = HyperIslandClient.post(
            app, title, content, ongoing = true,
            actions = buildActions(app), expand = buildExpand(title)
        )
        if (!ok) {
            unregisterActions()
            Log.w(TAG, "HyperIsland post failed; island skipped (no fallback)")
        } else {
            showing = true
        }
        return ok
    }

    fun progress(current: Int, total: Int) {
        val ctx = appContext ?: return
        if (!enabled || !wanted || confirming || current < MIN_PROGRESS_ROUND) return
        if (HostForeground.isVisible()) {
            if (showing) {
                HyperIslandClient.cancel(ctx)
                showing = false
            }
            return
        }
        val percent = if (total > 0) ((current * 100) / total).coerceIn(0, 100) else -1
        if (percent < 0) return
        synchronized(lock) {
            if (percent == lastProgress) return
            lastProgress = percent
        }
        update(ctx, lastTitle, lastContent, percent)
    }

    /** 实时状态：收起态显示最新一行，展开态保留最近几步。 */
    fun status(content: String) = step(TITLE_RUNNING, content)

    fun step(title: String, content: String, current: Int = -1, total: Int = -1) {
        val ctx = appContext ?: return
        if (!enabled || !wanted || confirming) return
        val foreground = HostForeground.isVisible()
        if (foreground && showing) {
            HyperIslandClient.cancel(ctx)
            showing = false
        }
        val percent = if (current >= 0 && total > 0) ((current * 100) / total).coerceIn(0, 100) else lastProgress
        val changed = synchronized(lock) {
            val changed = title != lastTitle || content != lastContent
            if (changed) {
                lastTitle = title
                lastContent = content
                if (history.lastOrNull() != content) {
                    history.add(content)
                    while (history.size > MAX_HISTORY) history.removeAt(0)
                }
            }
            lastProgress = percent
            changed
        }
        if (!changed || foreground) return
        update(ctx, title, content, percent)
    }

    fun subStep(name: String?, content: String) {
        val ctx = appContext ?: return
        if (!enabled || !wanted) return
        val prefix = name?.takeIf { it.isNotBlank() } ?: "子代理"
        status("$prefix · $content")
    }

    /**
     * 「询问」策略：在现有岛上原地换成确认界面，不拉起任何 Activity。
     * 用户点执行/取消后由 ToolConfirmBridge 回传，再调用 [endConfirm] 恢复运行态。
     */
    fun showConfirm(id: String, command: String): Boolean {
        val ctx = appContext ?: return false
        if (!enabled || !wanted || !showing || !hyperMode || HostForeground.isVisible()) return false
        val title = "需要确认（35 秒）"
        val content = command
        val allow = confirmPending(ctx, id, true)
        val deny = confirmPending(ctx, id, false)
        val actions = listOf(
            Notification.Action.Builder(actionIcon(ctx), "执行", allow).build(),
            Notification.Action.Builder(actionIcon(ctx), "取消", deny).build()
        )
        synchronized(lock) {
            confirming = true
            lastTitle = title
            lastContent = content
            if (history.lastOrNull() != "等待确认：$command") {
                history.add("等待确认：$command")
                while (history.size > MAX_HISTORY) history.removeAt(0)
            }
        }
        val ok = HyperIslandClient.post(
            ctx, title, content, ongoing = true,
            actions = actions,
            expand = IslandExpandView.buildConfirm(title, content, allow, deny),
            clearBeforePost = false
        )
        if (!ok) {
            synchronized(lock) { confirming = false }
            Log.w(TAG, "island confirm post failed")
        }
        return ok
    }

    /** 确认结束，恢复普通运行态（停止/引导按钮和步骤日志）。 */
    fun endConfirm(result: String) {
        val was = synchronized(lock) {
            val value = confirming
            confirming = false
            value
        }
        if (!was) return
        status(result.ifBlank { "继续执行…" })
    }

    private fun confirmPending(context: Context, id: String, allow: Boolean): PendingIntent {
        val intent = Intent(ToolConfirmIntents.ACTION_RESULT_LOCAL)
            .setPackage(context.packageName)
            .putExtra(ToolConfirmIntents.KEY_ID, id)
            .putExtra(ToolConfirmIntents.KEY_ALLOW, allow)
        return PendingIntent.getBroadcast(
            context,
            if (allow) REQ_CONFIRM_ALLOW else REQ_CONFIRM_DENY,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    /** 宿主回到前台：不显示岛，进度交给聊天卡片。确认中的岛保留，避免用户刚打开 app 就丢掉决策。 */
    fun onHostForeground() {
        val ctx = appContext ?: return
        if (!wanted || !showing || confirming) return
        HyperIslandClient.cancel(ctx)
        showing = false
        Log.i(TAG, "host foreground; island hidden")
    }

    /** 宿主退到后台：如果任务还在跑，把当前状态重新上岛。 */
    fun onHostBackground() {
        val ctx = appContext ?: return
        if (!wanted || !enabled || !hyperMode || showing || confirming) return
        val (title, content, progress) = synchronized(lock) {
            Triple(lastTitle, lastContent, lastProgress)
        }
        update(ctx, title.ifBlank { TITLE_RUNNING }, content.ifBlank { DEFAULT_CONTENT }, progress)
        Log.i(TAG, "host background; island posted")
    }

    fun finish(success: Boolean, message: String = "") {
        val ctx = appContext ?: return
        val gen = activeGen
        val wasHyper = hyperMode
        val hadIsland = showing
        wanted = false
        val title = if (success) "小爱已完成" else "小爱出了点问题"
        val content = when {
            message.isNotBlank() -> message
            success -> "任务完成"
            else -> "任务中断"
        }
        actionsEnabled = false
        unregisterActions()
        confirming = false
        synchronized(lock) {
            showing = false
            lastTitle = title
            lastContent = content
            lastProgress = -1
            history.clear()
            history.add(content)
        }
        if (!wasHyper) return
        if (!HostForeground.isVisible()) {
            HyperIslandClient.post(
                ctx, title, content, ongoing = false,
                actions = emptyList(),
                expand = buildExpand(title),
                clearBeforePost = false
            )
            // 结束态还在岛上停留几秒；这段时间继续吞宿主的岛通知，避免两个岛并排。
            hyperLinger = true
            hyperMode = false
            scheduleHyperDismiss(ctx, gen, HYPER_LINGER_MS)
        } else {
            // 前台不需要结束岛，卡片里已经有结果。
            if (hadIsland) HyperIslandClient.cancel(ctx)
            hyperLinger = false
            hyperMode = false
        }
    }

    fun hide() {
        val ctx = appContext ?: return
        activeGen = generation.incrementAndGet()
        wanted = false
        actionsEnabled = false
        confirming = false
        hyperLinger = false
        unregisterActions()
        synchronized(lock) {
            showing = false
            history.clear()
        }
        cancel(ctx)
    }

    fun repost() {
        val ctx = appContext ?: return
        synchronized(lock) {
            if (!showing) return
            update(ctx, lastTitle, lastContent, lastProgress)
        }
    }

    private fun update(context: Context, title: String, content: String, progress: Int) {
        if (!hyperMode || !wanted) return
        if (HostForeground.isVisible()) return
        val ok = HyperIslandClient.post(
            context, title, content, ongoing = true,
            actions = buildActions(context), expand = buildExpand(title),
            clearBeforePost = false
        )
        if (ok) showing = true
    }

    private fun buildExpand(title: String): RemoteViews? {
        val ctx = appContext
        val stop = if (actionsEnabled && stopCallback != null && ctx != null) stopAction(ctx).actionIntent else null
        val supplement = if (actionsEnabled && supplementCallback != null && ctx != null) supplementAction(ctx).actionIntent else null
        // 展开区只显示最近 3 步，避免内容变长把底部按钮顶出岛的可视范围。
        val content = synchronized(lock) { history.takeLast(3).joinToString("\n") }
        return IslandExpandView.build(title, content, stop, supplement)
    }

    private fun buildActions(context: Context): List<Notification.Action> {
        val actions = ArrayList<Notification.Action>(2)
        if (actionsEnabled && stopCallback != null) actions.add(stopAction(context))
        if (actionsEnabled && supplementCallback != null) actions.add(supplementAction(context))
        return actions
    }

    private fun stopAction(context: Context): Notification.Action {
        val intent = Intent(IslandIntents.ACTION_STOP).setPackage(context.packageName)
        val pending = PendingIntent.getBroadcast(
            context, REQ_STOP, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Action.Builder(actionIcon(context), "停止", pending).build()
    }

    private fun supplementAction(context: Context): Notification.Action {
        // HyperIsland 的岛 action 只支持按钮，不渲染 RemoteInput；
        // 用 Activity 收输入，通知栏里的回复仍然会把 RemoteInput 结果带回同一个 Activity。
        val intent = Intent()
            .setClassName(IslandIntents.SELF_PACKAGE, IslandIntents.SUPPLEMENT_ACTIVITY)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val pending = PendingIntent.getActivity(
            context, REQ_SUPPLEMENT, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
        )
        val remoteInput = RemoteInput.Builder(IslandIntents.KEY_SUPPLEMENT)
            .setLabel("引导要求…")
            .setAllowFreeFormInput(true)
            .build()
        return Notification.Action.Builder(actionIcon(context), "引导", pending)
            .addRemoteInput(remoteInput)
            .setAllowGeneratedReplies(true)
            .build()
    }

    private fun actionIcon(context: Context): Icon {
        val res = context.applicationInfo?.icon ?: android.R.drawable.stat_notify_chat
        return Icon.createWithResource(context, res)
    }

    private fun registerActions(context: Context) {
        if (stopCallback != null && stopReceiver == null) {
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(c: Context?, intent: Intent?) {
                    if (intent?.action != IslandIntents.ACTION_STOP) return
                    Log.i(TAG, "island stop clicked")
                    stopCallback?.invoke()
                    hide()
                }
            }
            try {
                context.registerReceiver(
                    receiver, IntentFilter(IslandIntents.ACTION_STOP), Context.RECEIVER_NOT_EXPORTED
                )
                stopReceiver = receiver
            } catch (t: Throwable) {
                Log.w(TAG, "register stop receiver failed: ${t.message}")
            }
        }
        if (supplementCallback != null && supplementReceiver == null) {
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(c: Context?, intent: Intent?) {
                    if (intent?.action != IslandIntents.ACTION_SUPPLEMENT_TEXT) return
                    val text = intent.getStringExtra(IslandIntents.KEY_SUPPLEMENT)?.trim().orEmpty()
                    if (text.isEmpty()) return
                    Log.i(TAG, "island supplement: $text")
                    supplementCallback?.invoke(text)
                    status("已收到引导：$text")
                }
            }
            try {
                // 只有持有模块签名权限的本模块进程能发这条补充，避免任意应用注入指令。
                context.registerReceiver(
                    receiver,
                    IntentFilter(IslandIntents.ACTION_SUPPLEMENT_TEXT),
                    IslandIntents.PERMISSION_INJECT,
                    null,
                    Context.RECEIVER_EXPORTED
                )
                supplementReceiver = receiver
            } catch (t: Throwable) {
                Log.w(TAG, "register supplement receiver failed: ${t.message}")
            }
        }
    }

    private fun unregisterActions() {
        val ctx = appContext
        stopReceiver?.let {
            try {
                ctx?.unregisterReceiver(it)
            } catch (_: Throwable) {
            }
        }
        supplementReceiver?.let {
            try {
                ctx?.unregisterReceiver(it)
            } catch (_: Throwable) {
            }
        }
        stopReceiver = null
        supplementReceiver = null
    }

    private fun cancel(context: Context) {
        unregisterActions()
        if (hyperMode) {
            HyperIslandClient.cancel(context)
        }
        hyperMode = false
        hyperLinger = false
        confirming = false
        synchronized(lock) {
            lastTitle = ""
            lastContent = ""
            lastProgress = -1
            history.clear()
        }
    }

    private fun scheduleHyperDismiss(context: Context, gen: Long, delayMs: Long) {
        Thread {
            try {
                Thread.sleep(delayMs)
            } catch (_: InterruptedException) {
            }
            if (activeGen == gen) {
                HyperIslandClient.cancel(context)
                hyperLinger = false
                confirming = false
                synchronized(lock) {
                    lastTitle = ""
                    lastContent = ""
                    lastProgress = -1
                    history.clear()
                }
            }
        }.apply {
            isDaemon = true
            name = "xiaoai-island-hyper-dismiss"
        }.start()
    }
}
