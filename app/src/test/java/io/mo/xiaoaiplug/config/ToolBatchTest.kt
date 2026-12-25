package io.mo.xiaoaiplug.config

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

class ToolBatchTest {
    @Test fun interruptCancelsActiveAndQueuedTools() {
        val pool = Executors.newSingleThreadExecutor()
        val started = CountDownLatch(1)
        val interrupted = CountDownLatch(1)
        val queuedRan = AtomicBoolean()
        val cancelled = AtomicBoolean()
        val owner = thread {
            try {
                runToolBatch(pool, listOf(1, 2), { false }, { _, e -> throw e }) { call, stopped ->
                    if (call == 1) {
                        started.countDown()
                        try {
                            CountDownLatch(1).await()
                        } catch (_: InterruptedException) {
                            if (stopped()) interrupted.countDown()
                        }
                    } else queuedRan.set(true)
                }
            } catch (_: InterruptedException) {
                cancelled.set(true)
            }
        }
        try {
            assertTrue(started.await(3, TimeUnit.SECONDS))
            owner.interrupt()
            owner.join(3000)
            assertTrue(cancelled.get())
            assertTrue(interrupted.await(3, TimeUnit.SECONDS))
            pool.submit {}.get(3, TimeUnit.SECONDS)
            assertFalse(queuedRan.get())
        } finally {
            owner.interrupt()
            pool.shutdownNow()
        }
    }

    @Test fun stopDuringConfirmationPreventsDispatch() {
        var stopped = false
        val result = Tools.execute(
            Tools.RUN_SHELL, JSONObject().put("command", "echo test"), null,
            allowMutating = { true }, shouldStop = { stopped }, capture = null,
            attachImage = {}, shellPolicy = Tools.ShellPolicy.ASK,
            confirmShell = { stopped = true; true }
        )
        assertEquals("error: 任务已停止", result)
    }

    @Test fun ownerMustStillHoldWritePermissionAfterConfirmation() {
        var owner = true
        val result = Tools.execute(
            Tools.RUN_SHELL, JSONObject().put("command", "am start -a android.intent.action.VIEW"), null,
            allowMutating = { owner }, shouldStop = { false }, capture = null,
            attachImage = {}, shellPolicy = Tools.ShellPolicy.ASK,
            confirmShell = { owner = false; true }
        )
        assertEquals(Tools.MUTATING_BLOCKED, result)
    }
}
