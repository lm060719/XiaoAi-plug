package io.mo.xiaoaiplug.config

import org.json.JSONArray
import org.json.JSONObject

/** 每次对话独立。并行批次整体判断，任何一项有进展都不能强制收尾。 */
internal class ToolLoopGuard(request: String) {
    enum class Decision(val hint: String = "") {
        CONTINUE,
        WARN("【系统】连续查询没有新结果。请利用已有信息回答，仍缺必要信息时请换一种方法。"),
        DATABASE("【系统】已多次扫描同一数据库。直接提取二进制字符串可能包含旧记录、遗漏最新变更，不能据此精确计数。请改用结构化查询，无法核实的部分直接说明。"),
        COUNT("【系统】用户只问数量。若已有可信统计，直接报告数量和统计范围，不要延伸调查其他类别。若仍缺必要证据，可继续查。"),
        EXPLORE("【系统】连续探查没有获得可靠结论。请优先回答已核实的部分，注明未知项。不要用数据库原始字符串或历史日志推算当前数量。"),
        FINISH
    }

    private val polling = Regex(
        "轮询|监控|监测|等待|等到|直到|每隔|定时|持续|反复|重试|采样|循环|每.{0,5}[秒分时]|polling|monitor|wait for|until",
        RegexOption.IGNORE_CASE
    ).containsMatchIn(request)
    private val exploration = ExplorationGuard(request)
    private val recent = ArrayDeque<Map<Pair<String, String>, String>>()
    private var repeats = 0
    private var database = ""
    private var scans = 0

    data class Observation(val name: String, val args: JSONObject, val result: String)

    fun observe(round: List<Observation>): Decision {
        if (polling) return Decision.CONTINUE
        val progress = exploration.observe(round)
        val batch = mutableMapOf<Pair<String, String>, String>()
        var eligible = round.isNotEmpty()
        val sources = mutableSetOf<String>()
        for ((tool, params, output) in round) {
            var scanOnly = false
            if (tool == Tools.RUN_SHELL) {
                val cmd = params.optString("command", params.optString("cmd")).trim()
                // 只用于判断重复，不修改 shell 执行权限。
                scanOnly = cmd.startsWith("strings ") && Tools.isReadOnlyShell("cat " + cmd.removePrefix("strings "))
                stringsDb.findAll(cmd).forEach { sources.add(it.groupValues[1]) }
            }
            // 外部工具的副作用未知。动作、等待和视觉交互也不参与重复判定。
            val spec = Tools.ALL.firstOrNull { it.name == tool }
            if (spec == null || tool in interactive ||
                (!scanOnly && (spec.mutatingWhen?.invoke(params) ?: spec.mutating))) {
                eligible = false
                continue
            }
            val key = tool to params.keys().asSequence().sorted().joinToString(",") {
                JSONArray().put(it).put(params.get(it)).toString()
            }
            if (batch.put(key, output)?.let { it != output } == true) eligible = false
        }
        // 换过滤条件查同一文件仅提示，不据此中断不同的查询。
        val source = sources.singleOrNull().orEmpty()
        scans = if (source.isNotEmpty() && source == database) scans + 1 else 1
        database = source
        if (eligible) {
            val unchanged = batch.all { (key, value) ->
                recent.lastOrNull { key in it }?.get(key) == value
            }
            repeats = if (unchanged) repeats + 1 else 0
            if (recent.size == 6) recent.removeFirst()
            recent.addLast(batch)
        } else {
            recent.clear()
            repeats = 0
        }
        return when {
            repeats >= 4 || progress == Decision.FINISH -> Decision.FINISH
            progress != Decision.CONTINUE -> progress
            repeats == 2 -> Decision.WARN
            scans == 3 -> Decision.DATABASE
            else -> Decision.CONTINUE
        }
    }

    companion object {
        private val interactive = setOf("ui_act", "ui_observe", "screen_shot", "get_screen_content", "read_sms_code")
        private val stringsDb = Regex("""\bstrings\s+(?:-n\s+\d+\s+)?["']?(/[^\s"'|;]+\.(?:db|sqlite3?))\b""")
    }
}
