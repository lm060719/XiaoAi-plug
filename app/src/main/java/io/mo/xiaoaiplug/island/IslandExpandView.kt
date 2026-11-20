package io.mo.xiaoaiplug.island

import android.app.PendingIntent
import android.util.Log
import android.view.View
import android.widget.RemoteViews
import io.mo.xiaoaiplug.R

/**
 * HyperIsland 展开态的自定义视图。
 *
 * HyperIsland 只有在收到 `focusIslandExpandRemoteViews` 时才会走它自己的岛渲染器；
 * 只发 title/content 会退回旧版模板——那份模板不能展开，看起来也和宿主焦点通知一样。
 * 这里把展开后的标题、正文和两个按钮交给 HyperIsland，收起态仍由它自己的 tiny 布局绘制。
 */
object IslandExpandView {

    private const val TAG = "XiaoAiIsland"

    fun build(
        title: String,
        content: String,
        stop: PendingIntent?,
        supplement: PendingIntent?
    ): RemoteViews? = try {
        val rv = RemoteViews(IslandIntents.SELF_PACKAGE, R.layout.island_expand)
        rv.setTextViewText(R.id.island_title, title)
        rv.setTextViewText(R.id.island_content, content)
        rv.setTextViewText(R.id.island_supplement, "引导")
        rv.setTextViewText(R.id.island_stop, "停止")
        if (stop != null) {
            rv.setOnClickPendingIntent(R.id.island_stop, stop)
        } else {
            rv.setViewVisibility(R.id.island_stop, View.GONE)
        }
        if (supplement != null) {
            rv.setOnClickPendingIntent(R.id.island_supplement, supplement)
        } else {
            rv.setViewVisibility(R.id.island_supplement, View.GONE)
        }
        rv
    } catch (t: Throwable) {
        Log.w(TAG, "expand view build failed: ${t.message}")
        null
    }

    /** 「询问」策略：左蓝色按钮执行，右红色按钮取消。 */
    fun buildConfirm(
        title: String,
        content: String,
        allow: PendingIntent?,
        deny: PendingIntent?
    ): RemoteViews? = try {
        val rv = RemoteViews(IslandIntents.SELF_PACKAGE, R.layout.island_expand)
        rv.setTextViewText(R.id.island_title, title)
        rv.setTextViewText(R.id.island_content, content)
        rv.setTextViewText(R.id.island_supplement, "执行")
        rv.setTextViewText(R.id.island_stop, "取消")
        if (allow != null) {
            rv.setOnClickPendingIntent(R.id.island_supplement, allow)
        } else {
            rv.setViewVisibility(R.id.island_supplement, View.GONE)
        }
        if (deny != null) {
            rv.setOnClickPendingIntent(R.id.island_stop, deny)
        } else {
            rv.setViewVisibility(R.id.island_stop, View.GONE)
        }
        rv
    } catch (t: Throwable) {
        Log.w(TAG, "confirm view build failed: ${t.message}")
        null
    }
}
