package io.mo.xiaoaiplug.island

/** 「询问」策略在岛上的确认按钮和宿主进程之间的固定名字。 */
object ToolConfirmIntents {
    /** 岛上的执行/取消按钮通过这个宿主进程内部广播回传。 */
    const val ACTION_RESULT_LOCAL = "io.mo.xiaoaiplug.tool.CONFIRM_RESULT_LOCAL"

    const val KEY_ID = "tool_confirm_id"
    const val KEY_ALLOW = "tool_confirm_allow"
}
