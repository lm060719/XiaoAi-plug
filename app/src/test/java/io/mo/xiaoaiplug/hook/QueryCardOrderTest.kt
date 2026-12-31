package io.mo.xiaoaiplug.hook

import org.junit.Assert.*
import org.junit.Test

class QueryCardOrderTest {
    private val order = QueryCardOrder()

    @Test fun earlyAnswerInsertsQuestionOnceAcrossBothSinks() {
        val cards = mutableListOf<String>()
        order.beforeAnswer("a") {
            repeat(2) {
                assertFalse(order.shouldSkip("a"))
                order.onAdded("a")
            }
            cards.add("question")
        }
        cards.add("answer")
        order.beforeAnswer("a") { fail("duplicate") }
        if (!order.shouldSkip("a")) cards.add("late question")
        assertEquals(listOf("question", "answer"), cards)
        assertFalse(order.shouldSkip("follow-up"))
    }

    @Test fun existingNativeQuestionNeedsNoPlaceholder() {
        order.onAdded("a")
        order.beforeAnswer("a") { fail("already present") }
        assertFalse(order.shouldSkip("a"))
    }

    @Test fun failedInsertionAllowsNativeQuestionAndRetry() {
        assertThrows(IllegalStateException::class.java) {
            order.beforeAnswer("a") { error("unavailable") }
        }
        assertFalse(order.shouldSkip("a"))
        order.beforeAnswer("a") {}
        assertTrue(order.shouldSkip("a"))
    }
}
