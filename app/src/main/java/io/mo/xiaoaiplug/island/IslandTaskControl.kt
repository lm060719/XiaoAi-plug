package io.mo.xiaoaiplug.island

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * 岛上的操作和正在跑的 AI 任务之间的桥。
 *
 * 岛在小爱进程里，AI 调用也在小爱进程里的后台线程；停止/补充只需要在进程内传两个信号：
 *  - 停止：置取消标记并中断线程，AI 循环在下一轮立刻收尾
 *  - 补充：入队，AI 循环在下一轮把这句话附到最后一条工具结果后面
 */
object IslandTaskControl {

    @Volatile
    var currentKey: String? = null
        private set

    private val cancelled = ConcurrentHashMap.newKeySet<String>()
    private val supplements = ConcurrentHashMap<String, ConcurrentLinkedQueue<String>>()
    private val threads = ConcurrentHashMap<String, Thread>()

    fun start(key: String, thread: Thread) {
        currentKey = key
        cancelled.remove(key)
        supplements.remove(key)
        threads[key] = thread
    }

    fun finish(key: String) {
        cancelled.remove(key)
        supplements.remove(key)
        threads.remove(key)
        if (currentKey == key) currentKey = null
    }

    fun cancel(key: String? = currentKey) {
        val k = key ?: return
        cancelled.add(k)
        threads[k]?.interrupt()
    }

    fun isCancelled(key: String): Boolean = cancelled.contains(key)

    /**
     * 当前真正在跑的 AI 任务。线程已死或已取消都返回 null，避免把新说话注入一个收尾中的任务。
     */
    fun runningKey(): String? = currentKey?.takeIf { key ->
        key !in cancelled && threads[key]?.isAlive != false
    }

    /** 返回 false = 当前没有在跑的任务、任务已取消，或文本为空。 */
    fun supplement(key: String? = currentKey, text: String): Boolean {
        val k = key ?: return false
        if (k != currentKey || k in cancelled) return false
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return false
        supplements.getOrPut(k) { ConcurrentLinkedQueue() }.add(trimmed)
        return true
    }

    fun takeSupplement(key: String): String? = supplements[key]?.poll()
}
