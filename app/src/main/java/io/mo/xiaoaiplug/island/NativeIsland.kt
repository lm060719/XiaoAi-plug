package io.mo.xiaoaiplug.island

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.util.Log
import java.util.concurrent.atomic.AtomicLong

/**
 * 超级岛 / 焦点通知。
 *
 * 只在注入到超级小爱进程后使用：通知是以宿主身份发的，合并的也是宿主自己的岛。
 * 宿主 7.13.x 没有安装包里写死的模板类名，所以默认走 [IslandTemplates] 的手写 JSON。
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

    fun applyEnabled(on: Boolean) {
        enabled = on
        if (!on) hide()
    }

    fun isShowing(): Boolean = showing

    fun begin(
        context: Context,
        title: String = TITLE_RUNNING,
        content: String = DEFAULT_CONTENT,
        onStop: (() -> Unit)? = null
    ): Boolean {
        if (!enabled) return false
        val app = context.applicationContext ?: return false
        val nm = app.getSystemService(NotificationManager::class.java) ?: return false
        if (!nm.areNotificationsEnabled()) {
            Log.w(TAG, "notifications disabled; island skipped")
            return false
        }
        appContext = app
        HostIslandBridge.refresh(nm)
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
        val ok = post(app, title, content, ongoing = true, progress = -1)
        if (!ok) {
            synchronized(lock) { showing = false }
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
        post(ctx, lastTitle, lastContent, ongoing = true, progress = percent)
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
        post(ctx, title, content, ongoing = true, progress = percent)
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
        synchronized(lock) {
            showing = false
            lastTitle = title
            lastContent = content
            lastProgress = -1
        }
        post(ctx, title, content, ongoing = false, progress = -1)
        val delay = if (HostIslandBridge.isMerged()) MERGED_LINGER_MS else LINGER_MS
        scheduleDismiss(ctx, gen, delay)
    }

    fun hide() {
        val ctx = appContext ?: return
        activeGen = generation.incrementAndGet()
        synchronized(lock) { showing = false }
        cancel(ctx)
    }

    fun repost() {
        val ctx = appContext ?: return
        synchronized(lock) {
            if (!showing) return
            post(ctx, lastTitle, lastContent, ongoing = true, progress = lastProgress)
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
        progress: Int
    ): Boolean {
        return try {
            val nm = context.getSystemService(NotificationManager::class.java) ?: return false
            ensureChannel(nm)
            val param = IslandTemplates.buildParam(context, title, text, progress, stopAction = false)
            val pics = IslandTemplates.iconBundle(context)
            val extras = Bundle().apply {
                putString("miui.focus.param", param)
                putBundle("miui.focus.pics", pics)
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
                HostIslandBridge.merge(title, text, param, pics, null, ongoing)
            } else {
                null
            }
            if (merged != null && HostIslandBridge.hostId() >= 0) {
                nm.notify(HostIslandBridge.hostTag(), HostIslandBridge.hostId(), merged)
                try {
                    nm.cancel(NOTIFICATION_ID)
                } catch (_: Throwable) {
                }
                Log.i(TAG, "island merged: $title / $text (progress=$progress)")
            } else {
                nm.notify(NOTIFICATION_ID, notification)
                Log.i(TAG, "island notified: $title / $text (progress=$progress)")
            }
            true
        } catch (t: Throwable) {
            Log.w(TAG, "island post failed: ${t.message}")
            false
        }
    }

    private fun ensureChannel(nm: NotificationManager) {
        if (nm.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(CHANNEL_ID, CHANNEL_NAME, NotificationManager.IMPORTANCE_HIGH).apply {
            setShowBadge(false)
            enableVibration(false)
            setSound(null, null)
        }
        nm.createNotificationChannel(channel)
    }

    private fun cancel(context: Context) {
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
