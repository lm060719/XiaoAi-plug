package io.mo.xiaoaiplug.hook

import android.os.SystemClock
import io.mo.xiaoaiplug.config.AiClient

/**
 * 每次问话的显示状态。按 harness 的轨迹组织：
 *
 *   思考（本轮） → 正文（本轮） → 工具执行 → 思考（下一轮） → …
 *
 * 思考和工具执行都是正文里的独立块，不再把各轮思考合并到顶部的一个区域。
 * 工具块可点击展开，显示实际命令/参数、完整结果和耗时。
 * 最后一段（最终答案）仍然走原生答案 TextView，渲染器把它放在轨迹末尾。
 */
internal class ReplyPresentation(
    private val showThinking: Boolean,
    private val now: () -> Long = { SystemClock.elapsedRealtime() }
) {

    internal enum class ToolStatus { RUNNING, DONE, FAILED }

    internal sealed class Segment {
        data class Thinking(
            val text: String,
            val live: Boolean,
            val durationMs: Long,
            val expanded: Boolean
        ) : Segment()

        data class Text(val text: String) : Segment()

        /** 一次工具执行：name 用于区分 run_shell 的命令展示，args 是实际命令/参数，output 是完整结果。 */
        data class Tool(
            val name: String,
            val label: String,
            val args: String,
            val status: ToolStatus,
            val detail: String,
            val output: String,
            val durationMs: Long,
            val expanded: Boolean
        ) : Segment()
    }

    /** text 是当前轮正文/最终答案，走原生答案 TextView；segments 是它上方按顺序排列的轨迹块。 */
    data class Display(
        val text: String,
        val segments: List<Segment> = emptyList(),
        val waiting: Boolean = false,
        val running: Boolean = false
    )

    private val segments = ArrayList<Segment>()
    private var liveThinkingIndex = -1
    private var thinkingStartedAt = 0L
    private var liveText = ""
    /** 当前轮是否已经有正文或工具步骤；上一轮的轨迹不能把这一轮的等待动画顶掉。 */
    private var roundHasBody = false
    private var complete = false

    @Synchronized fun onThinking(text: String) {
        if (!showThinking) return
        val value = text.trim()
        if (value.isBlank()) return
        val index = liveThinkingIndex
        val existing = segments.getOrNull(index) as? Segment.Thinking
        if (existing != null) {
            segments[index] = existing.copy(text = value)
            return
        }
        segments.add(Segment.Thinking(text = value, live = true, durationMs = 0, expanded = false))
        liveThinkingIndex = segments.lastIndex
        thinkingStartedAt = now()
    }

    @Synchronized fun onAnswer(text: String) {
        liveText = text
        roundHasBody = text.isNotBlank()
    }

    /**
     * 一轮确定要调用工具：先把本轮思考收口，再把本轮正文定稿成轨迹里的文本块，
     * 每个工具调用各自成为一个可展开的执行块。下一轮的思考会作为新块追加在后面。
     */
    @Synchronized fun onToolRound(text: String, calls: List<AiClient.ToolCallInfo>) {
        finalizeThinking()
        text.trim().takeIf { it.isNotEmpty() }?.let { segments.add(Segment.Text(it)) }
        for (call in calls) {
            segments.add(
                Segment.Tool(
                    name = call.name,
                    label = call.label,
                    args = call.detail,
                    status = ToolStatus.RUNNING,
                    detail = "",
                    output = "",
                    durationMs = 0,
                    expanded = false
                )
            )
        }
        liveText = ""
        roundHasBody = calls.isNotEmpty() || text.isNotBlank()
    }

    @Synchronized fun onToolResults(results: List<AiClient.ToolResultInfo>) {
        var next = 0
        for (index in segments.indices) {
            val segment = segments[index] as? Segment.Tool ?: continue
            if (segment.status != ToolStatus.RUNNING) continue
            val result = results.getOrNull(next++) ?: break
            segments[index] = segment.copy(
                status = if (result.ok) ToolStatus.DONE else ToolStatus.FAILED,
                detail = result.detail,
                output = result.output,
                durationMs = result.durationMs
            )
        }
        // 工具步已经结束，接下来等下一轮模型；等待动画应该重新亮起。
        roundHasBody = false
    }

    @Synchronized fun onComplete(text: String) {
        finalizeThinking()
        liveText = text
        complete = true
    }

    /** 用户点了停止：立即收口并显示反馈，真正的中断由 IslandTaskControl 走官方停止路径。 */
    @Synchronized fun onStopping() {
        finalizeThinking()
        liveText = "正在停止…"
        complete = true
        roundHasBody = true
    }

    @Synchronized fun onCancel() {
        finalizeThinking()
        liveText = ""
        complete = true
    }

    /** 本轮作废：收口思考、撤回未定稿正文；已经完成的历史块保留。 */
    @Synchronized fun onDiscard() {
        finalizeThinking()
        liveText = ""
        roundHasBody = false
    }

    @Synchronized fun toggleThinking(index: Int) {
        val segment = segments.getOrNull(index) as? Segment.Thinking ?: return
        segments[index] = segment.copy(expanded = !segment.expanded)
    }

    @Synchronized fun toggleTool(index: Int) {
        val segment = segments.getOrNull(index) as? Segment.Tool ?: return
        segments[index] = segment.copy(expanded = !segment.expanded)
    }

    @Synchronized fun display(fallback: String): Display {
        val body = liveText.trim()
        val waiting = !complete && body.isBlank() && !roundHasBody
        return Display(body.ifBlank { fallback }, segments.toList(), waiting, running = !complete)
    }

    fun text(fallback: String): String = display(fallback).text

    private fun finalizeThinking() {
        val index = liveThinkingIndex
        liveThinkingIndex = -1
        val segment = segments.getOrNull(index) as? Segment.Thinking ?: return
        segments[index] = segment.copy(
            live = false,
            durationMs = (now() - thinkingStartedAt).coerceAtLeast(0)
        )
    }
}
