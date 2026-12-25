package io.mo.xiaoaiplug.config

import java.util.concurrent.ExecutorService
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** 停止标记由这一批工具持有，主任务收尾清理后仍然有效。 */
internal fun <T, R> runToolBatch(
    pool: ExecutorService,
    calls: List<T>,
    shouldStop: () -> Boolean,
    onFailure: (T, Throwable) -> R,
    execute: (T, () -> Boolean) -> R
): List<R> {
    fun stopped() = shouldStop() || Thread.currentThread().isInterrupted
    if (stopped()) return emptyList()
    if (calls.size == 1) return listOf(execute(calls.single(), ::stopped))

    val cancelled = List(calls.size) { AtomicBoolean() }
    val futures = mutableListOf<Future<R>>()
    try {
        for ((index, call) in calls.withIndex()) {
            if (stopped()) return emptyList()
            futures += pool.submit<R> {
                fun aborted() = cancelled[index].get() || stopped()
                if (aborted()) throw InterruptedException()
                execute(call, ::aborted)
            }
        }
        return futures.mapIndexed { index, future ->
            if (stopped()) return emptyList()
            try {
                future.get(40, TimeUnit.SECONDS)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                throw e
            } catch (e: Exception) {
                cancelled[index].set(true)
                future.cancel(true)
                if (stopped()) return emptyList()
                onFailure(calls[index], e)
            }
        }
    } finally {
        cancelled.forEach { it.set(true) }
        futures.asReversed().forEach { it.cancel(true) }
    }
}
