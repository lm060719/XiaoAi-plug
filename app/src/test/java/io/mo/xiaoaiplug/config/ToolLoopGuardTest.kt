package io.mo.xiaoaiplug.config

import io.mo.xiaoaiplug.config.ToolLoopGuard.Decision.*
import io.mo.xiaoaiplug.config.ToolLoopGuard.Observation
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

class ToolLoopGuardTest {
    private val guard = ToolLoopGuard("手机有几个模块")
    private fun query(cmd: String, result: String = "42") =
        Observation("run_shell", JSONObject().put("command", cmd), result)
    private val a = query("ls /data")
    private val b = query("getprop")

    @Test fun warnsThenStopsUnchangedQueries() {
        val decisions = List(5) { guard.observe(listOf(a)) }
        assertEquals(listOf(CONTINUE, CONTINUE, WARN, CONTINUE, FINISH), decisions)
    }

    @Test fun alternatingQueriesAlsoStop() {
        val decisions = List(6) { guard.observe(listOf(if (it % 2 == 0) a else b)) }
        assertEquals(WARN, decisions[3])
        assertEquals(FINISH, decisions.last())
    }

    @Test fun parallelProgressKeepsLongTasksRunning() {
        repeat(80) {
            assertEquals(CONTINUE, guard.observe(listOf(a, query("df", it.toString()))))
            assertEquals(CONTINUE, guard.observe(listOf(a, query("cat /data/page$it"))))
        }
    }

    @Test fun newEvidenceResetsWarning() {
        repeat(4) { guard.observe(listOf(a)) }
        assertEquals(CONTINUE, guard.observe(listOf(query("ls /data", "43"))))
        assertEquals(CONTINUE, guard.observe(listOf(a)))
    }

    @Test fun actionsAndInteractiveStepsBreakTheCycle() {
        for (step in listOf(query("am start example"), Observation("ui_observe", JSONObject(), "same"),
            Observation("external_tool", JSONObject(), "ok"))) {
            repeat(4) { guard.observe(listOf(a)) }
            assertEquals(CONTINUE, guard.observe(listOf(a, step)))
            assertEquals(CONTINUE, guard.observe(listOf(a)))
        }
    }

    @Test fun pollingIsExempt() {
        val polling = ToolLoopGuard("每隔 10 秒查一次，直到完成")
        repeat(20) { assertEquals(CONTINUE, polling.observe(listOf(a))) }
    }

    @Test fun changingDatabaseFiltersOnlyPromptsForBetterEvidence() {
        repeat(12) {
            val scan = query("strings -n 4 /data/modules_config.db | grep pattern$it", "row$it")
            assertEquals(if (it == 2) DATABASE else CONTINUE, guard.observe(listOf(scan)))
        }
    }

    @Test fun replayModuleCountStopsAfterFailedSqliteAlternatives() {
        val rounds = listOf(
            listOf(query("ls /data/adb/modules"), Observation("list_apps", JSONObject(), "apps")),
            listOf(query("ls -d */ | wc -l", "22")),
            listOf(query("find /data/adb -iname modules_config.db", "/data/config.db")),
            listOf(query("sqlite3 /data/config.db .tables", "(无输出, exit=127)")),
            listOf(query("strings /data/config.db | grep pkg", "old rows")),
            listOf(query("which sqlite3 busybox python", "/system/bin/busybox")),
            listOf(query("/bin/busybox --list | grep -i sqlite", "rc=1"))
        )
        assertEquals(listOf(CONTINUE, COUNT, CONTINUE, CONTINUE, EXPLORE, CONTINUE, FINISH),
            rounds.map(guard::observe))
    }

    @Test fun reliableResultOrParallelProgressResetsExploration() {
        repeat(10) {
            repeat(3) { i -> guard.observe(listOf(query("which sqlite3 tool$i", "(无输出, exit=1)"))) }
            val progress = if (it % 2 == 0) listOf(query("which sqlite3", "/system/bin/sqlite3"))
                else listOf(query("which sqlite3", "rc=1"), query("ls /data/$it"))
            assertEquals(CONTINUE, guard.observe(progress))
        }
    }

    @Test fun multiStepRequestsDoNotGetCountShortcut() {
        for (request in listOf("分析有几个模块并列出作用", "统计每个目录有多少文件", "有几个模块？然后比较版本", "有几个模块，分别叫什么")) {
            val complex = ToolLoopGuard(request)
            repeat(12) {
                assertEquals(CONTINUE, complex.observe(listOf(query("which sqlite3 tool$it", "rc=1"))))
            }
        }
    }

    @Test fun changingRawScansAfterCountAreNotIndependentConfirmation() {
        assertEquals(COUNT, guard.observe(listOf(query("ls /modules | wc -l", "22"))))
        val decisions = List(4) { guard.observe(listOf(query("grep -ao pattern$it /data/modules.db", "pkg$it"))) }
        assertEquals(EXPLORE, decisions[1])
        assertEquals(FINISH, decisions.last())
    }
}
