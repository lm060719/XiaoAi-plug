package io.mo.xiaoaiplug.config

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.Executor

class McpToolCacheTest {
    private val tasks = ArrayDeque<Runnable>()
    private var now = 0L
    private var generation = 0
    private var offline = false
    private val server = McpServerConfig("id", "test", url = "https://test")
    private val cache = McpToolCache(Executor { tasks.addLast(it) }, { now }) {
        check(!offline)
        listOf(McpTool(it.id, it.name, "tool${++generation}", "", JSONObject()))
    }

    @Test fun prewarmDeduplicatesAndRefreshNeverBlocksStaleRead() {
        repeat(3) { assertTrue(cache.get(server, false).isEmpty()) }
        assertEquals(1, tasks.size)
        tasks.removeFirst().run()
        assertEquals("tool1", cache.get(server).single().name)
        now += 300_001
        repeat(3) { assertEquals("tool1", cache.get(server).single().name) }
        assertEquals(1, tasks.size)
        tasks.removeFirst().run()
        assertEquals("tool2", cache.get(server).single().name)
        offline = true
        now += 300_001
        cache.get(server)
        tasks.removeFirst().run()
        assertEquals("tool2", cache.get(server).single().name)
        assertTrue(tasks.isEmpty())
        now += 60_001
        cache.get(server)
        assertEquals(1, tasks.size)
    }

    @Test fun serverChangesAndInvalidationIsolatePendingResults() {
        cache.get(server, false)
        val changed = server.copy(headers = "X-Profile: new")
        assertTrue(cache.get(changed, false).isEmpty())
        tasks.removeLast().run()
        tasks.removeFirst().run()
        assertEquals("tool1", cache.get(changed).single().name)
        assertTrue(cache.get(changed.copy(enabled = false)).isEmpty())
        assertTrue(tasks.isEmpty())
        assertTrue(cache.get(changed.copy(url = "https://other"), false).isEmpty())
        cache.clear(server.id)
        tasks.removeFirst().run()
        assertTrue(cache.get(changed.copy(url = "https://other"), false).isEmpty())
        assertEquals(1, tasks.size)
    }
}
