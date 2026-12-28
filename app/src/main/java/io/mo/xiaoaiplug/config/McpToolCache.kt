package io.mo.xiaoaiplug.config

import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit

/** 同一配置共享一次刷新。仅首次无缓存时等待，刷新和失败冷却期间继续使用旧列表。 */
internal class McpToolCache(
    private val executor: Executor,
    private val now: () -> Long = { System.nanoTime() / 1_000_000 },
    private val load: (McpServerConfig) -> List<McpTool>
) {
    private class Entry(val server: McpServerConfig) {
        var tools: List<McpTool>? = null
        var refreshAt = Long.MIN_VALUE
        var pending: CompletableFuture<List<McpTool>>? = null
    }

    private val entries = mutableMapOf<String, Entry>()

    @Synchronized
    fun clear(id: String?) {
        if (id == null) entries.clear() else entries.remove(id)
    }

    fun get(server: McpServerConfig, waitCold: Boolean = true): List<McpTool> {
        if (!server.enabled) return emptyList()
        val pending = synchronized(this) {
            val entry = entries[server.id]?.takeIf { it.server == server }
                ?: Entry(server).also { entries[server.id] = it }
            if (now() < entry.refreshAt) return entry.tools.orEmpty()
            val future = entry.pending ?: refresh(entry)
            if (!waitCold || entry.tools != null) return entry.tools.orEmpty()
            future
        }
        return try {
            pending.get(12, TimeUnit.SECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            emptyList()
        } catch (_: java.util.concurrent.TimeoutException) {
            emptyList()
        }
    }

    private fun refresh(entry: Entry): CompletableFuture<List<McpTool>> {
        val future = CompletableFuture<List<McpTool>>()
        entry.pending = future
        executor.execute {
            val tools = runCatching { load(entry.server) }.getOrNull()
            synchronized(this) {
                // 被清空或配置变化时，旧任务只会写到已脱离 entries 的对象。
                if (tools != null) entry.tools = tools
                entry.refreshAt = now() + if (tools == null) 60_000 else 300_000
                entry.pending = null
                future.complete(entry.tools.orEmpty())
            }
        }
        return future
    }
}
