package io.mo.xiaoaiplug.island

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.RemoteInput
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.util.Log
import java.util.concurrent.atomic.AtomicLong

/**
 * 超级岛 / 焦点通知。
 *
 * 只在注入到超级小爱进程后使用：通知以宿主身份发出，合并的也是宿主自己的岛。
 *
 * 岛内操作：
 *  - action_1 = 停止：广播 → 取消当前 AI 任务
 *  - action_2 = 补充：RemoteInput → 把用户补充的要求塞进正在跑的 AI 循环
 */
object NativeIsland {

    private const val TAG = "XiaoAiIsland"
    private const val CHANNEL_ID = "xiaoai_island"
    private const val CHANNEL_NAME = "小爱任务进度"
    private const val NOTIFICATION_ID = 23066
    private const val TITLE_RUNNING = "小爱正在执行"
    private const val DEFAULT_CONTENT = "正在理解你的问题…"
    private const val MIN_PROGRESS_ROUND = 3
    private const val LINGER_MS = 10_000L
    private const val MERGED_LINGER_MS = 1_200L

    private const val ACTION_STOP = "io.mo.xiaoaiplug.island.STOP"
    private const val ACTION_SUPPLEMENT = "io.mo.xiaoaiplug.island.SUPPLEMENT"
    private const val KEY_SUPPLEMENT = "island_supplement"
    private const val REQ_STOP = 2
    private const val REQ_SUPPLEMENT = 3

    private val lock = Any()
    private val generation = AtomicLong(0)

    @Volatile
    private var enabled: Boolean = true
    @Volatile
    private var showing: Boolean = false
    @Volatile
    private var appContext: Context? = null
    @Volatile
    private var activeGen: Long = 0

    private var lastTitle: String = ""
    private var lastContent: String = ""
    private var lastProgress: Int = -1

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

    fun begin(
        context: Context,
        title: String = TITLE_RUNNING,
        content: String = DEFAULT_CONTENT,
        onStop: (() -> Unit)? = null,
        onSupplement: ((String) -> Unit)? = null
    ): Boolean {
        if (!enabled) return false
        val app = context.applicationContext ?: return false
        val nm = app.getSystemService(NotificationManager::class.java) ?: return false
        if (!nm.areNotificationsEnabled()) {
            Log.w(TAG, "notifications disabled; island skipped")
            return false
        }
        appContext = app
        stopCallback = onStop
        supplementCallback = onSupplement
        actionsEnabled = onStop != null || onSupplement != null
        HostIslandBridge.refresh(nm)
        if (actionsEnabled) registerActions(app)
        activeGen = generation.incrementAndGet()
        synchronized(lock) {
            showing = true
            lastTitle = title
            lastContent = content
            lastProgress = -1
        }
        if (!hasFocusPermission(app)) {
            Log.w(TAG, "focus permission not granted; island may not show")
        }
        val ok = post(
            app, title, content, ongoing = true, progress = -1,
            stop = stopCallback != null, supplement = supplementCallback != null
        )
        if (!ok) {
            synchronized(lock) { showing = false }
            unregisterActions()
            Log.w(TAG, "island unavailable, task continues headless")
        }
        return ok
    }

    fun progress(current: Int, total: Int) {
        val ctx = appContext ?: return
        if (!enabled || !showing || current < MIN_PROGRESS_ROUND) return
        val percent = if (total > 0) ((current * 100) / total).coerceIn(0, 100) else -1
        if (percent < 0) return
        synchronized(lock) {
            if (percent == lastProgress) return
            lastProgress = percent
        }
        post(
            ctx, lastTitle, lastContent, ongoing = true, progress = percent,
            stop = actionsEnabled && stopCallback != null,
            supplement = actionsEnabled && supplementCallback != null
        )
    }

    fun step(title: String, content: String, current: Int = -1, total: Int = -1) {
        val ctx = appContext ?: return
        if (!enabled || !showing) return
        val percent = if (current >= 0 && total > 0) ((current * 100) / total).coerceIn(0, 100) else lastProgress
        synchronized(lock) {
            lastTitle = title
            lastContent = content
            lastProgress = percent
        }
        post(
            ctx, title, content, ongoing = true, progress = percent,
            stop = actionsEnabled && stopCallback != null,
            supplement = actionsEnabled && supplementCallback != null
        )
    }

    fun subStep(name: String?, content: String) {
        val ctx = appContext ?: return
        if (!enabled || !showing) return
        val prefix = name?.takeIf { it.isNotBlank() } ?: "子代理"
        step(TITLE_RUNNING, "$prefix · $content")
    }

    fun finish(success: Boolean, message: String = "") {
        val ctx = appContext ?: return
        if (!enabled || !showing) return
        val gen = activeGen
        val title = if (success) "小爱已完成" else "小爱出了点问题"
        val content = when {
            message.isNotBlank() -> message
            success -> "任务完成"
            else -> "任务中断"
        }
        actionsEnabled = false
        unregisterActions()
        synchronized(lock) {
            showing = false
            lastTitle = title
            lastContent = content
            lastProgress = -1
        }
        post(ctx, title, content, ongoing = false, progress = -1, stop = false, supplement = false)
        val delay = if (HostIslandBridge.isMerged()) MERGED_LINGER_MS else LINGER_MS
        scheduleDismiss(ctx, gen, delay)
    }

    fun hide() {
        val ctx = appContext ?: return
        activeGen = generation.incrementAndGet()
        actionsEnabled = false
        unregisterActions()
        synchronized(lock) { showing = false }
        cancel(ctx)
    }

    fun repost() {
        val ctx = appContext ?: return
        synchronized(lock) {
            if (!showing) return
            post(
                ctx, lastTitle, lastContent, ongoing = true, progress = lastProgress,
                stop = actionsEnabled && stopCallback != null,
                supplement = actionsEnabled && supplementCallback != null
            )
        }
    }

    fun canPostNotifications(context: Context): Boolean = try {
        context.getSystemService(NotificationManager::class.java)?.areNotificationsEnabled() == true
    } catch (_: Throwable) {
        false
    }

    fun hasFocusPermission(context: Context): Boolean = try {
        val uri = Uri.parse("content://miui.statusbar.notification.public")
        val extras = Bundle().apply { putString("package", context.packageName) }
        context.contentResolver.call(uri, "canShowFocus", null, extras)?.getBoolean("canShowFocus", false) == true
    } catch (_: Throwable) {
        false
    }

    /** 0=不支持，1/2=焦点通知，>=3=超级岛。只用于日志/诊断。 */
    fun supportLevel(context: Context): Int = try {
        val protocol = Settings.System.getInt(context.contentResolver, "notification_focus_protocol", 0)
        if (protocol > 0) protocol else {
            val cls = Class.forName("android.os.SystemProperties")
            val getBoolean = cls.getDeclaredMethod("getBoolean", String::class.java, Boolean::class.javaPrimitiveType)
            if (getBoolean.invoke(null, "persist.sys.feature.island", false) == true) 2 else 0
        }
    } catch (_: Throwable) {
        0
    }

    private fun post(
        context: Context,
        title: String,
        text: String,
        ongoing: Boolean,
        progress: Int,
        stop: Boolean,
        supplement: Boolean
    ): Boolean {
        return try {
            val nm = context.getSystemService(NotificationManager::class.java) ?: return false
            ensureChannel(nm)
            val param = IslandTemplates.buildParam(context, title, text, progress, stop, supplement)
            val pics = IslandTemplates.iconBundle(context)
            val actions = Bundle().apply {
                if (stop) putParcelable("miui.focus.action_1", stopAction(context))
                if (supplement) putParcelable("miui.focus.action_2", supplementAction(context))
            }
            val extras = Bundle().apply {
                putString("miui.focus.param", param)
                putBundle("miui.focus.pics", pics)
                if (actions.size() > 0) putBundle("miui.focus.actions", actions)
            }
            val notification = Notification.Builder(context, CHANNEL_ID)
                .setSmallIcon(context.applicationInfo?.icon ?: android.R.drawable.stat_notify_chat)
                .setContentTitle(title)
                .setContentText(text)
                .setOngoing(ongoing)
                .setOnlyAlertOnce(true)
                .setShowWhen(false)
                .setAutoCancel(!ongoing)
                .setCategory(Notification.CATEGORY_PROGRESS)
                .setContentIntent(HostLauncher.pendingIntent(context))
                .addExtras(extras)
                .build()

            val merged = if (HostIslandBridge.available()) {
                HostIslandBridge.merge(
                    title, text, param, pics,
                    if (actions.size() > 0) actions else null,
                    ongoing
                )
            } else {
                null
            }
            if (merged != null && HostIslandBridge.hostId() >= 0) {
                nm.notify(HostIslandBridge.hostTag(), HostIslandBridge.hostId(), merged)
                try {
                    nm.cancel(NOTIFICATION_ID)
                } catch (_: Throwable) {
                }
                Log.i(TAG, "island merged: $title / $text (progress=$progress, actions=$stop/$supplement)")
            } else {
                nm.notify(NOTIFICATION_ID, notification)
                Log.i(TAG, "island notified: $title / $text (progress=$progress, actions=$stop/$supplement)")
            }
            true
        } catch (t: Throwable) {
            Log.w(TAG, "island post failed: ${t.message}")
            false
        }
    }

    private fun stopAction(context: Context): Notification.Action {
        val intent = Intent(ACTION_STOP).setPackage(context.packageName)
        val pending = PendingIntent.getBroadcast(
            context, REQ_STOP, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Action.Builder(actionIcon(context), "停止", pending).build()
    }

    private fun supplementAction(context: Context): Notification.Action {
        val intent = Intent(ACTION_SUPPLEMENT).setPackage(context.packageName)
        // RemoteInput 要求 PendingIntent 可变，系统才能把用户输入填进来
        val pending = PendingIntent.getBroadcast(
            context, REQ_SUPPLEMENT, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
        )
        val remoteInput = RemoteInput.Builder(KEY_SUPPLEMENT)
            .setLabel("补充要求…")
            .setAllowFreeFormInput(true)
            .build()
        return Notification.Action.Builder(actionIcon(context), "补充", pending)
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
                    if (intent?.action != ACTION_STOP) return
                    Log.i(TAG, "island stop clicked")
                    stopCallback?.invoke()
                    hide()
                }
            }
            try {
                context.registerReceiver(receiver, IntentFilter(ACTION_STOP), Context.RECEIVER_NOT_EXPORTED)
                stopReceiver = receiver
            } catch (t: Throwable) {
                Log.w(TAG, "register stop receiver failed: ${t.message}")
            }
        }
        if (supplementCallback != null && supplementReceiver == null) {
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(c: Context?, intent: Intent?) {
                    if (intent?.action != ACTION_SUPPLEMENT) return
                    val text = RemoteInput.getResultsFromIntent(intent)
                        ?.getCharSequence(KEY_SUPPLEMENT)?.toString()?.trim().orEmpty()
                    if (text.isEmpty()) return
                    Log.i(TAG, "island supplement: $text")
                    supplementCallback?.invoke(text)
                    step(TITLE_RUNNING, "已收到补充：$text")
                }
            }
            try {
                context.registerReceiver(receiver, IntentFilter(ACTION_SUPPLEMENT), Context.RECEIVER_NOT_EXPORTED)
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

    private fun ensureChannel(nm: NotificationManager) {
        val existing = nm.getNotificationChannel(CHANNEL_ID)
        if (existing != null) {
            if (existing.importance == NotificationManager.IMPORTANCE_NONE) {
                Log.w(TAG, "island notification channel is disabled")
            }
            return
        }
        val channel = NotificationChannel(CHANNEL_ID, CHANNEL_NAME, NotificationManager.IMPORTANCE_HIGH).apply {
            setShowBadge(false)
            enableVibration(false)
            setSound(null, null)
        }
        nm.createNotificationChannel(channel)
    }

    private fun cancel(context: Context) {
        unregisterActions()
        HostIslandBridge.restore(context)
        try {
            context.getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_ID)
        } catch (_: Throwable) {
        }
        synchronized(lock) {
            lastTitle = ""
            lastContent = ""
            lastProgress = -1
        }
    }

    private fun scheduleDismiss(context: Context, gen: Long, delayMs: Long) {
        Thread {
            try {
                Thread.sleep(delayMs)
            } catch (_: InterruptedException) {
            }
            if (activeGen == gen) cancel(context)
        }.apply {
            isDaemon = true
            name = "xiaoai-island-dismiss"
        }.start()
    }
}
