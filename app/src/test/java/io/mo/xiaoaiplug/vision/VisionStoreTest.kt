package io.mo.xiaoaiplug.vision

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

class VisionStoreTest {

    @Before
    fun clear() = VisionStore.clear()

    @Test
    fun extractsMarkerIds() {
        val text = "已截图 1080x2400\n[截图#i1 1080x2400]"
        assertEquals(listOf("i1"), VisionStore.extractIds(text))
    }

    @Test
    fun extractsMultipleMarkersAndDeduplicates() {
        val text = "[截图#i1 100x100] ... [截图#i2 100x100] ... [截图#i1 100x100]"
        assertEquals(listOf("i1", "i2"), VisionStore.extractIds(text))
    }

    @Test
    fun ignoresTextWithoutMarker() {
        assertEquals(emptyList<String>(), VisionStore.extractIds("普通工具结果"))
    }

    @Test
    fun storesAndExpires() {
        val id = VisionStore.put("base64-data", now = 0L)
        assertEquals("base64-data", VisionStore.get(id, now = 1_000L))
        assertNull(VisionStore.get(id, now = 30L * 60 * 1000 + 1))
    }

    @Test
    fun evictsOldestBeyondCapacity() {
        val ids = (0 until 9).map { VisionStore.put("img-$it", now = it.toLong()) }
        assertNull(VisionStore.get(ids.first(), now = 100L))
        assertEquals("img-8", VisionStore.get(ids.last(), now = 100L))
    }
}
