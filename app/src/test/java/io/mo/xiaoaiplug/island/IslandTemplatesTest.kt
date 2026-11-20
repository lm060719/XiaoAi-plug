package io.mo.xiaoaiplug.island

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class IslandTemplatesTest {

    @Test
    fun fallbackHasIslandPayload() {
        val v2 = JSONObject(
            IslandTemplates.fallbackParam("小爱正在执行", "正在理解你的问题…", -1, false)
        ).getJSONObject("param_v2")

        val base = v2.getJSONObject("baseInfo")
        assertEquals("小爱正在执行", base.getString("title"))
        assertEquals("正在理解你的问题…", base.getString("content"))
        assertFalse(v2.getBoolean("islandFirstFloat"))
        assertTrue(v2.has("param_island"))
        assertFalse(v2.has("progressInfo"))
        assertFalse(v2.has("actions"))
    }

    @Test
    fun fallbackCarriesProgressAndStopAction() {
        val v2 = JSONObject(
            IslandTemplates.fallbackParam("小爱正在执行", "处理中", 42, true)
        ).getJSONObject("param_v2")

        assertEquals(42, v2.getJSONObject("progressInfo").getInt("progress"))
        assertEquals(2, v2.getJSONObject("param_island").getInt("islandProperty"))
        assertEquals(1, v2.getJSONArray("actions").length())
        assertTrue(v2.getBoolean("islandFirstFloat"))
    }

    @Test
    fun fallbackSupportsSupplementAction() {
        val v2 = JSONObject(
            IslandTemplates.fallbackParam("小爱正在执行", "处理中", -1, false, true)
        ).getJSONObject("param_v2")

        val actions = v2.getJSONArray("actions")
        assertEquals(1, actions.length())
        assertEquals("miui.focus.action_2", actions.getJSONObject(0).getString("action"))
        assertTrue(v2.getBoolean("islandFirstFloat"))
    }
}
