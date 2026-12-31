package io.mo.xiaoaiplug.config

import io.mo.xiaoaiplug.config.ToolLoopGuard.Decision
import io.mo.xiaoaiplug.config.ToolLoopGuard.Observation

/** 独立于完全重复检测。只给单一计数问题提前收尾，复杂请求仍使用原预算。 */
internal class ExplorationGuard(request: String) {
    private val simple = countQuestion.matches(request.trim()) && !multiStep.containsMatchIn(request)
    private var stalled = 0
    private var failedProbe = false
    private var countSeen = false
    private var database: String? = null

    fun observe(round: List<Observation>): Decision {
        if (!simple || round.isEmpty()) return Decision.CONTINUE
        var missed = false
        var count = false
        var allProbes = true
        val databases = mutableSetOf<String>()
        for (call in round) {
            if (call.name != Tools.RUN_SHELL) {
                allProbes = false
                continue
            }
            val cmd = call.args.optString("command", call.args.optString("cmd")).trim()
            val output = call.result.trim()
            val raw = cmd.split(Regex("[;|&]")).any { rawScan.containsMatchIn(it) && dbPath.containsMatchIn(it) }
            if (raw) dbPath.findAll(cmd).forEach { databases.add(it.value) }
            val failed = output.isEmpty() || failure.containsMatchIn(output)
            val lookup = lookupCommand.containsMatchIn(cmd) && sqlite.containsMatchIn(cmd) &&
                !sqliteBinary.containsMatchIn(output)
            if (failed || lookup) missed = true
            if (!raw && !failed && countCommand.containsMatchIn(cmd) && number.containsMatchIn(output)) {
                count = true
            }
            // 统计工具失败、找不到读取程序、直接扫二进制文件都不能证明当前记录数。
            if (!raw && !lookup && !(failed && (Tools.isReadOnlyShell(cmd) || cmd.startsWith("sqlite3 ")))) {
                allProbes = false
            }
        }
        val source = databases.singleOrNull()
        if (!allProbes || databases.size > 1 || (source != null && database != null && source != database)) {
            failedProbe = false
            stalled = 0
            database = null
        }
        if (allProbes && databases.size <= 1) {
            if (source != null) database = source
            failedProbe = failedProbe || missed
            if (failedProbe || countSeen) stalled++
        }
        if (count && !countSeen) {
            countSeen = true
            return Decision.COUNT
        }
        return when {
            stalled >= 4 -> Decision.FINISH
            stalled == 2 -> Decision.EXPLORE
            else -> Decision.CONTINUE
        }
    }

    companion object {
        private val countQuestion = Regex("""[^，,。！？?!；;\n]{0,24}(?:几个|多少|数量|总数)[\p{L}\d ]{0,12}[？?。]?""")
        private val multiStep = Regex("并|再|分别|每个|各自|对比|比较|分析|然后|列出|哪些|为什么|排查|检查|验证|测试|统计每|逐|以及|同时|安装后|卸载|删除|清理|修改")
        private val dbPath = Regex("""/[\w./-]+\.(?:db|sqlite3?)\b""")
        private val rawScan = Regex("""(?:^|[;|&\s/])(?:strings|grep|egrep|hexdump|xxd)\s""")
        private val sqlite = Regex("""(?i)\bsqlite3?\b""")
        private val sqliteBinary = Regex("""(?m)(?:^|\s)(?:/\S*/)?sqlite3?(?:\s|$)""")
        private val lookupCommand = Regex("""(?:^|[;|&\s/])(?:which|command -v|find|busybox --list|toybox --help)\s""")
        private val failure = Regex("""(?i)^(?:\(无输出|error:|rc=[1-9]\d*$|[^\n]*(?:not found|no such file|permission denied)$)""")
        private val countCommand = Regex("""(?i)\bwc\s+-l\b|\bcount\s*\(""")
        private val number = Regex("""(?m)^\s*\d+\s*$""")
    }
}
