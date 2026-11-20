package io.mo.xiaoaiplug.hook

import io.mo.xiaoaiplug.config.AiClient
import org.junit.Assert.*
import org.junit.Test

class ReplyPresentationTest {

    private fun presentation(showThinking: Boolean = true, clock: () -> Long = { 0L }) =
        ReplyPresentation(showThinking, clock)

    private fun call(label: String, detail: String = "") =
        AiClient.ToolCallInfo("tool", label, detail)

    private fun thinking(text: String, live: Boolean, durationMs: Long) =
        ReplyPresentation.Segment.Thinking(text, live, durationMs, expanded = false)

    private fun tool(
        label: String,
        name: String = "tool",
        args: String = "",
        status: ReplyPresentation.ToolStatus = ReplyPresentation.ToolStatus.RUNNING,
        detail: String = "",
        output: String = "",
        durationMs: Long = 0,
        expanded: Boolean = false
    ) = ReplyPresentation.Segment.Tool(name, label, args, status, detail, output, durationMs, expanded)

    @Test fun eachRoundAlternatesThinkingTextAndToolExecution() {
        var time = 1_000L
        val reply = presentation(clock = { time })

        reply.onThinking("先查电量")
        assertEquals(thinking("先查电量", live = true, 0), reply.display("").segments[0])

        time = 3_000L
        reply.onToolRound("我先查一下电量", listOf(call("电量与充电状态")))
        val afterTool = reply.display("")
        assertEquals("", afterTool.text)
        assertEquals(3, afterTool.segments.size)
        assertEquals(thinking("先查电量", live = false, 2000), afterTool.segments[0])
        assertEquals(ReplyPresentation.Segment.Text("我先查一下电量"), afterTool.segments[1])
        assertEquals(tool("电量与充电状态"), afterTool.segments[2])
        assertFalse(afterTool.waiting)

        reply.onToolResults(listOf(AiClient.ToolResultInfo("tool", ok = true)))
        assertEquals(
            ReplyPresentation.ToolStatus.DONE,
            (reply.display("").segments[2] as ReplyPresentation.Segment.Tool).status
        )

        time = 4_000L
        reply.onThinking("电量确认")
        reply.onComplete("电量是 80%")

        val done = reply.display("")
        assertEquals("电量是 80%", done.text)
        assertEquals(4, done.segments.size)
        assertEquals(thinking("电量确认", live = false, 0), done.segments[3])
        assertFalse(done.waiting)
    }

    @Test fun toolDetailsCarryCommandOutputAndDuration() {
        val reply = presentation()
        reply.onToolRound("", listOf(call("执行 shell 命令", detail = "id")))
        assertEquals(tool("执行 shell 命令", args = "id"), reply.display("").segments.single())

        reply.onToolResults(listOf(AiClient.ToolResultInfo(
            "tool", ok = true, output = "uid=0(root)", durationMs = 120
        )))
        val done = reply.display("").segments.single() as ReplyPresentation.Segment.Tool
        assertEquals(ReplyPresentation.ToolStatus.DONE, done.status)
        assertEquals("uid=0(root)", done.output)
        assertEquals(120, done.durationMs)

        reply.toggleTool(0)
        assertTrue((reply.display("").segments.single() as ReplyPresentation.Segment.Tool).expanded)
        reply.toggleTool(0)
        assertFalse((reply.display("").segments.single() as ReplyPresentation.Segment.Tool).expanded)
    }

    @Test fun failedToolStepCarriesItsReasonAndOutput() {
        val reply = presentation()
        reply.onToolRound("", listOf(call("执行 shell 命令"), call("WiFi 状态")))
        reply.onToolResults(listOf(
            AiClient.ToolResultInfo("tool", ok = false, detail = "权限不足", output = "error: 权限不足"),
            AiClient.ToolResultInfo("tool", ok = true, output = "已连接")
        ))
        val segments = reply.display("").segments
        val first = segments[0] as ReplyPresentation.Segment.Tool
        val second = segments[1] as ReplyPresentation.Segment.Tool
        assertEquals(ReplyPresentation.ToolStatus.FAILED, first.status)
        assertEquals("权限不足", first.detail)
        assertEquals("error: 权限不足", first.output)
        assertEquals(ReplyPresentation.ToolStatus.DONE, second.status)
        assertEquals("已连接", second.output)
    }

    @Test fun discardOnlyRemovesTheUncommittedRound() {
        val reply = presentation()
        reply.onToolRound("先查电量", listOf(call("电量")))
        reply.onToolResults(listOf(AiClient.ToolResultInfo("tool", ok = true)))
        reply.onAnswer("半句残片")
        reply.onDiscard()
        assertEquals("", reply.display("").text)
        assertEquals(2, reply.display("").segments.size)
        reply.onComplete("电量是 80%")
        assertEquals("电量是 80%", reply.text(""))
        assertEquals(2, reply.display("").segments.size)
    }

    @Test fun waitingEndsAsSoonAsTheRoundHasTextOrTools() {
        val reply = presentation()
        assertTrue(reply.display("").waiting)
        reply.onThinking("分析中")
        assertTrue(reply.display("").waiting)
        reply.onAnswer("我先查一下")
        assertFalse(reply.display("").waiting)
        reply.onToolRound("我先查一下", listOf(call("电量")))
        assertFalse(reply.display("").waiting)
        reply.onComplete("完成")
        assertFalse(reply.display("").waiting)
    }

    @Test fun hidingThinkingKeepsTheBodyAndToolTrail() {
        val reply = presentation(showThinking = false)
        reply.onThinking("不应出现")
        reply.onToolRound("先查电量", listOf(call("电量")))
        reply.onComplete("电量是 80%")
        val display = reply.display("")
        assertEquals("电量是 80%", display.text)
        assertTrue(display.segments.none { it is ReplyPresentation.Segment.Thinking })
        assertEquals(2, display.segments.size)
    }

    @Test fun eachThinkingBlockTogglesIndependently() {
        var time = 0L
        val reply = presentation(clock = { time })
        reply.onThinking("第一轮")
        time = 1_000L
        reply.onToolRound("", listOf(call("工具")))
        reply.onToolResults(listOf(AiClient.ToolResultInfo("tool", ok = true)))
        time = 2_000L
        reply.onThinking("第二轮")
        reply.onComplete("答案")

        val segments = reply.display("").segments
        assertEquals(3, segments.size)
        assertFalse((segments[0] as ReplyPresentation.Segment.Thinking).expanded)
        assertFalse((segments[2] as ReplyPresentation.Segment.Thinking).expanded)

        reply.toggleThinking(0)
        assertTrue((reply.display("").segments[0] as ReplyPresentation.Segment.Thinking).expanded)
        assertFalse((reply.display("").segments[2] as ReplyPresentation.Segment.Thinking).expanded)
    }
}
