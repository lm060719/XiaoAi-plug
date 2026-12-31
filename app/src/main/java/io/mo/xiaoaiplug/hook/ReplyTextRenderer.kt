package io.mo.xiaoaiplug.hook

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import io.mo.xiaoaiplug.config.Tools
import java.lang.ref.WeakReference
import java.util.Locale
import java.util.WeakHashMap
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 在原生答案 TextView 上方渲染整条轨迹：
 *
 *   思考块 → 本轮正文 → 工具执行块 → 下一轮思考块 → …
 *
 * 思考块和工具块都能单独点击展开；工具展开后显示实际命令/参数、完整结果和耗时。
 * 最终答案仍然写在原生答案 TextView 上，放在轨迹末尾。
 */
internal object ReplyTextRenderer {

    private class TranscriptBlock(
        context: Context,
        val trail: LinearLayout,
        val loading: NativeThinkingIndicator?,
        val stop: TextView,
        val rows: MutableList<Row> = ArrayList()
    ) : LinearLayout(context)

    private sealed class Row(val view: View) {
        class Thinking(
            val box: LinearLayout,
            val header: TextView,
            val scroll: DetailScrollView,
            val content: TextView
        ) : Row(box)

        class Text(val body: TextView) : Row(body)

        class Tool(
            val box: LinearLayout,
            val header: TextView,
            val details: LinearLayout,
            val argsLabel: TextView,
            val argsView: TextView,
            val outputLabel: TextView,
            val outputView: TextView
        ) : Row(box)
    }

    private val blocks = WeakHashMap<TextView, WeakReference<TranscriptBlock>>()

    fun render(
        answer: TextView,
        display: ReplyPresentation.Display,
        onToggleThinking: (Int) -> Unit,
        onToggleTool: (Int) -> Unit,
        onStop: (() -> Unit)? = null
    ) {
        if (answer.text.toString() != display.text) answer.text = display.text
        answer.visibility = if (display.text.isBlank()) View.GONE else View.VISIBLE

        // 让视图树持有轨迹状态，避免 GC 后重复嵌套。弱引用仅用于找回换绑前的容器。
        var block = (answer.parent as? TranscriptBlock) ?: blocks[answer]?.get()
        if (block != null && answer.parent !== block) {
            // 卡片重新绑定/换容器时，旧 wrapper 必须摘掉；否则旧轨迹和旧停止按钮会和新的一份同时留在界面上。
            (block.parent as? ViewGroup)?.removeView(block)
            blocks.remove(answer)
            block = null
        }
        if (block == null && display.segments.isEmpty() && !display.waiting && !display.running) return
        if (block == null) {
            block = createBlock(answer) ?: return
            blocks[answer] = WeakReference(block)
        }
        block.loading?.setWaiting(display.waiting)
        block.trail.visibility = if (display.segments.isEmpty() && !display.running) View.GONE else View.VISIBLE
        block.stop.visibility = if (display.running && onStop != null) View.VISIBLE else View.GONE
        if (display.running && onStop != null) {
            styleStop(block.stop, answer)
            block.stop.setOnClickListener { onStop() }
        }
        syncRows(block, answer, display.segments, onToggleThinking, onToggleTool)
    }

    private fun createBlock(answer: TextView): TranscriptBlock? {
        val parent = answer.parent as? ViewGroup ?: return null
        val index = parent.indexOfChild(answer)
        if (index < 0) return null
        val context = answer.context
        val originalParams = answer.layoutParams
        originalParams.height = ViewGroup.LayoutParams.WRAP_CONTENT

        val loading = NativeThinkingIndicator.create(context)
        val trail = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        val stop = TextView(context)
        val root = TranscriptBlock(context, trail, loading, stop).apply { orientation = LinearLayout.VERTICAL }
        if (loading != null) {
            root.addView(loading.view, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                leftMargin = answer.paddingLeft
                rightMargin = answer.paddingRight
            })
        }
        root.addView(trail, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ))
        stop.apply {
            text = "停止"
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            isClickable = true
            isFocusable = true
            setPadding(0, dp(context, 8), dp(context, 4), dp(context, 8))
            visibility = View.GONE
        }
        trail.addView(stop, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(context, 6) })

        // wrapper 继承原生位置/边距，原 TextView 保留 id 和 ViewHolder 引用。
        parent.removeViewAt(index)
        parent.addView(root, index, originalParams)
        root.addView(answer, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ))
        return root
    }

    private fun syncRows(
        block: TranscriptBlock,
        answer: TextView,
        segments: List<ReplyPresentation.Segment>,
        onToggleThinking: (Int) -> Unit,
        onToggleTool: (Int) -> Unit
    ) {
        while (block.rows.size > segments.size) {
            val row = block.rows.removeAt(block.rows.lastIndex)
            block.trail.removeView(row.view)
        }
        for (i in segments.indices) {
            val segment = segments[i]
            var row = block.rows.getOrNull(i)
            if (row != null && !sameKind(row, segment)) {
                block.trail.removeView(row.view)
                block.rows.removeAt(i)
                row = null
            }
            if (row == null) {
                row = createRow(answer, segment)
                block.rows.add(i, row)
                block.trail.addView(row.view, i, LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(answer.context, 6) })
            }
            updateRow(row, segment, answer, i, onToggleThinking, onToggleTool)
        }
    }

    private fun sameKind(row: Row, segment: ReplyPresentation.Segment): Boolean = when (segment) {
        is ReplyPresentation.Segment.Thinking -> row is Row.Thinking
        is ReplyPresentation.Segment.Text -> row is Row.Text
        is ReplyPresentation.Segment.Tool -> row is Row.Tool
    }

    private fun createRow(answer: TextView, segment: ReplyPresentation.Segment): Row = when (segment) {
        is ReplyPresentation.Segment.Thinking -> createThinkingRow(answer)
        is ReplyPresentation.Segment.Text -> Row.Text(TextView(answer.context))
        is ReplyPresentation.Segment.Tool -> createToolRow(answer)
    }

    private fun createThinkingRow(answer: TextView): Row.Thinking {
        val context = answer.context
        val box = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(context, 12), dp(context, 6), dp(context, 12), dp(context, 6))
        }
        val header = TextView(context).apply {
            setPadding(0, dp(context, 4), 0, dp(context, 4))
            minHeight = dp(context, 32)
            gravity = Gravity.CENTER_VERTICAL
        }
        val scroll = DetailScrollView(context, maxDp = 160)
        val content = TextView(context).apply { setLineSpacing(dp(context, 2).toFloat(), 1f) }
        scroll.addView(content, ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ))
        box.addView(header, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ))
        box.addView(scroll, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(context, 4) })
        return Row.Thinking(box, header, scroll, content)
    }

    private fun createToolRow(answer: TextView): Row.Tool {
        val context = answer.context
        val box = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(context, 12), dp(context, 2), dp(context, 12), dp(context, 2))
        }
        val header = TextView(context).apply {
            setPadding(0, dp(context, 6), 0, dp(context, 6))
            minHeight = dp(context, 36)
            gravity = Gravity.CENTER_VERTICAL
        }
        val details = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, 0, dp(context, 8))
            visibility = View.GONE
        }
        val argsLabel = detailLabel(context, "参数")
        val argsView = detailText(context)
        val argsScroll = DetailScrollView(context, maxDp = 120)
        argsScroll.addView(argsView, ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ))
        val outputLabel = detailLabel(context, "结果")
        val outputView = detailText(context)
        val outputScroll = DetailScrollView(context, maxDp = 220)
        outputScroll.addView(outputView, ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ))

        details.addView(argsLabel, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ))
        details.addView(argsScroll, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ))
        details.addView(outputLabel, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(context, 4) })
        details.addView(outputScroll, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ))
        box.addView(header, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ))
        box.addView(details, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ))
        return Row.Tool(box, header, details, argsLabel, argsView, outputLabel, outputView)
    }

    private fun detailLabel(context: Context, text: String): TextView =
        TextView(context).apply {
            this.text = text
            setPadding(0, dp(context, 6), 0, dp(context, 2))
        }

    private fun detailText(context: Context): TextView =
        TextView(context).apply {
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
            setLineSpacing(dp(context, 2).toFloat(), 1f)
        }

    private fun updateRow(
        row: Row,
        segment: ReplyPresentation.Segment,
        answer: TextView,
        index: Int,
        onToggleThinking: (Int) -> Unit,
        onToggleTool: (Int) -> Unit
    ) {
        val context = answer.context
        val baseColor = answer.currentTextColor
        when (segment) {
            is ReplyPresentation.Segment.Thinking -> {
                row as Row.Thinking
                val color = withAlpha(baseColor, 0.6f)
                for (textView in listOf(row.header, row.content)) {
                    textView.setTextColor(color)
                    textView.setTextSize(TypedValue.COMPLEX_UNIT_PX, answer.textSize * 0.85f)
                    textView.typeface = answer.typeface
                    textView.letterSpacing = answer.letterSpacing
                }
                row.box.background = GradientDrawable().apply {
                    cornerRadius = dp(context, 10).toFloat()
                    setColor(withAlpha(baseColor, 0.05f))
                    setStroke(dp(context, 1), withAlpha(baseColor, 0.08f))
                }
                row.header.text = thinkingTitle(segment)
                row.header.contentDescription =
                    "${row.header.text}，点击${if (segment.expanded) "收起" else "展开"}"
                row.header.setOnClickListener { onToggleThinking(index) }
                row.scroll.visibility = if (segment.expanded) View.VISIBLE else View.GONE
                row.scroll.updateText(row.content, segment.text)
            }
            is ReplyPresentation.Segment.Text -> {
                row as Row.Text
                styleBody(row.body, answer)
                if (row.body.text.toString() != segment.text) row.body.text = segment.text
                row.body.setPadding(
                    answer.paddingLeft, dp(context, 4),
                    answer.paddingRight, dp(context, 4)
                )
            }
            is ReplyPresentation.Segment.Tool -> {
                row as Row.Tool
                val color = withAlpha(baseColor, 0.8f)
                row.header.setTextColor(color)
                row.header.setTextSize(TypedValue.COMPLEX_UNIT_PX, answer.textSize * 0.9f)
                row.header.typeface = answer.typeface
                row.header.letterSpacing = answer.letterSpacing
                row.header.text = toolTitle(segment)
                row.header.contentDescription =
                    "${row.header.text}，点击${if (segment.expanded) "收起" else "查看详情"}"
                row.header.setOnClickListener { onToggleTool(index) }
                row.box.background = GradientDrawable().apply {
                    cornerRadius = dp(context, 10).toFloat()
                    setColor(withAlpha(baseColor, 0.04f))
                    setStroke(dp(context, 1), withAlpha(baseColor, 0.07f))
                }
                row.details.visibility = if (segment.expanded) View.VISIBLE else View.GONE
                if (segment.expanded) {
                    for (label in listOf(row.argsLabel, row.outputLabel)) {
                        label.setTextColor(withAlpha(baseColor, 0.55f))
                        label.setTextSize(TypedValue.COMPLEX_UNIT_PX, answer.textSize * 0.8f)
                        label.typeface = answer.typeface
                    }
                    val argsLabel = if (segment.name == Tools.RUN_SHELL) "命令" else "参数"
                    if (row.argsLabel.text.toString() != argsLabel) row.argsLabel.text = argsLabel
                    row.argsView.setTextColor(withAlpha(baseColor, 0.75f))
                    row.argsView.setTextSize(TypedValue.COMPLEX_UNIT_PX, answer.textSize * 0.85f)
                    val args = segment.args.ifBlank { "（无参数）" }
                    if (row.argsView.text.toString() != args) row.argsView.text = args
                    row.outputView.setTextColor(withAlpha(baseColor, 0.85f))
                    row.outputView.setTextSize(TypedValue.COMPLEX_UNIT_PX, answer.textSize * 0.85f)
                    val output = when {
                        segment.status == ReplyPresentation.ToolStatus.RUNNING -> "执行中…"
                        segment.output.isBlank() -> "（无输出）"
                        else -> segment.output
                    }
                    if (row.outputView.text.toString() != output) row.outputView.text = output
                }
            }
        }
    }

    private fun styleBody(textView: TextView, answer: TextView) {
        textView.setTextColor(answer.currentTextColor)
        textView.setTextSize(TypedValue.COMPLEX_UNIT_PX, answer.textSize)
        textView.typeface = answer.typeface
        textView.letterSpacing = answer.letterSpacing
        textView.setLineSpacing(dp(textView.context, 2).toFloat(), 1f)
    }

    /** 执行中的卡片底部停止文字按钮；完成/失败后自动隐藏。 */
    private fun styleStop(stop: TextView, answer: TextView) {
        stop.setTextColor(Color.rgb(255, 107, 107))
        stop.setTextSize(TypedValue.COMPLEX_UNIT_PX, answer.textSize * 0.9f)
        stop.typeface = answer.typeface
        stop.letterSpacing = answer.letterSpacing
        stop.background = null
    }

    private fun thinkingTitle(segment: ReplyPresentation.Segment.Thinking): String {
        val arrow = if (segment.expanded) "▾" else "▸"
        val label = when {
            segment.live -> "思考中…"
            segment.durationMs <= 0 -> "思考"
            else -> "思考 · 持续了 " + seconds(segment.durationMs)
        }
        return "$arrow $label"
    }

    private fun toolTitle(segment: ReplyPresentation.Segment.Tool): String {
        val arrow = if (segment.expanded) "▾" else "▸"
        val icon = when (segment.status) {
            ReplyPresentation.ToolStatus.RUNNING -> "⚙"
            ReplyPresentation.ToolStatus.DONE -> "✓"
            ReplyPresentation.ToolStatus.FAILED -> "✗"
        }
        val suffix = when {
            segment.status == ReplyPresentation.ToolStatus.RUNNING -> "…"
            else -> buildString {
                if (segment.durationMs > 0) append(" · ").append(seconds(segment.durationMs))
                if (segment.status == ReplyPresentation.ToolStatus.FAILED && segment.detail.isNotBlank()) {
                    append("：").append(segment.detail.take(60))
                }
            }
        }
        return "$arrow $icon ${segment.label}$suffix"
    }

    private fun seconds(ms: Long): String =
        String.format(Locale.US, "%.1f 秒", ms / 1000.0)

    private fun withAlpha(color: Int, ratio: Float): Int = Color.argb(
        (Color.alpha(color) * ratio).roundToInt(), Color.red(color), Color.green(color), Color.blue(color)
    )

    private fun dp(context: Context, value: Int): Int =
        (value * context.resources.displayMetrics.density).roundToInt()

    /** 最大 [maxDp]；短内容自然收缩，长内容只滚动区域内部。 */
    private class DetailScrollView(context: Context, private val maxDp: Int = 160) : ScrollView(context) {
        private var pendingScroll: Int? = null
        private var touching = false

        init {
            isFillViewport = false
            isVerticalScrollBarEnabled = true
            isNestedScrollingEnabled = true
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
        }

        fun updateText(content: TextView, text: String) {
            if (content.text.toString() == text) return
            // 阅读旧内容时保持位置；停留在底部时跟随新内容。
            pendingScroll = if (!touching && !canScrollVertically(1)) Int.MAX_VALUE else scrollY
            content.text = text
            requestLayout()
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val cap = dp(context, maxDp)
            val available = if (MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.UNSPECIFIED) cap
            else min(cap, MeasureSpec.getSize(heightMeasureSpec))
            super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(available, MeasureSpec.AT_MOST))
        }

        override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
            super.onLayout(changed, left, top, right, bottom)
            pendingScroll?.let { target ->
                val end = ((getChildAt(0)?.height ?: 0) - height + paddingTop + paddingBottom).coerceAtLeast(0)
                scrollTo(0, min(target, end))
                pendingScroll = null
            }
        }

        override fun dispatchTouchEvent(event: MotionEvent): Boolean {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    touching = true
                    pendingScroll = null
                    parent?.requestDisallowInterceptTouchEvent(true)
                }
                MotionEvent.ACTION_MOVE -> pendingScroll = null
            }
            val handled = super.dispatchTouchEvent(event)
            if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
                touching = false
                parent?.requestDisallowInterceptTouchEvent(false)
            }
            return handled
        }
    }
}
