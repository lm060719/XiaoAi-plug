package io.mo.xiaoaiplug.config

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ResponseSpeedTest {
    private val config = AiConfig(
        provider = "openai", endpoint = "https://model.test/v1", apiKey = "test", model = "",
        systemPrompt = "", enabled = true, blockViewJump = true, jumpAllowWords = "",
        blockWebSearch = true, webSearchAllowWords = "", speakAnswer = true
    )

    @Test fun matchOnlyWholeSingleRequests() {
        assertEquals(SimpleQuery.BATTERY, SimpleQuery.match("请问手机还剩多少电？"))
        assertEquals(SimpleQuery.TIME, SimpleQuery.match("现在几点了"))
        assertEquals(SimpleQuery.VOLUME, SimpleQuery.match("当前媒体音量是多少"))
        assertEquals(SimpleQuery.WEATHER, SimpleQuery.match("明天天气如何"))
        assertEquals(SimpleQuery.CHAT, SimpleQuery.match("你好"))
        for (text in listOf("耳机还剩多少电", "纽约现在几点", "把音量调到多少合适", "现在几点了顺便查天气", "你好，打开微信")) {
            assertNull(text, SimpleQuery.match(text))
        }
    }

    @Test fun unofferedToolCannotExecute() {
        val result = Tools.execute("current_time", JSONObject(), null, { true }, { false }, null, {},
            offered = emptyList())
        assertTrue(result.startsWith("error: unknown tool"))
    }

    @Test fun reasoningUsesOnlySelectedProtocolAndKnownKeys() {
        fun body(provider: AiProvider, mode: String) =
            JSONObject().also { Reasoning.applyTo(it, provider, mode) }
        for (provider in AiProvider.entries) {
            assertEquals(0, body(provider, "").length())
            assertEquals(0, body(provider, "unknown").length())
        }
        assertEquals("low", body(AiProvider.OPENAI, "low").getString("reasoning_effort"))
        assertEquals("none", body(AiProvider.OPENAI, "none").getString("reasoning_effort"))
        assertEquals("disabled", body(AiProvider.ANTHROPIC, "none").getJSONObject("thinking").getString("type"))
        assertEquals("high", body(AiProvider.ANTHROPIC, "high").getJSONObject("output_config").getString("effort"))
        assertFalse(body(AiProvider.SILICONFLOW, "none").getBoolean("enable_thinking"))
        assertTrue(Reasoning.rejected(400, "Unsupported reasoning_effort"))
        assertTrue(Reasoning.rejected(422, "unknown enable_thinking"))
        assertFalse(Reasoning.rejected(400, "unsupported tools"))
        assertFalse(Reasoning.rejected(500, "thinking"))
    }

    @Test fun cacheStatsOnlyWhenReported() {
        assertNull(cachedInputTokens(JSONObject()))
        assertEquals(1024, cachedInputTokens(JSONObject("""{"usage":{"prompt_tokens_details":{"cached_tokens":1024}}}""")))
        assertEquals(0, cachedInputTokens(JSONObject("""{"message":{"usage":{"cache_read_input_tokens":0}}}""")))
    }

    @Test fun promptPrefixIsStableAcrossEquivalentToolOrders() {
        val a = Tools.enabled("weather,current_time,device_status")
        val b = Tools.enabled("device_status,weather,current_time")
        assertEquals(3, a.size)
        assertEquals(Tools.toPromptSpec(a), Tools.toPromptSpec(b))
        assertEquals(Tools.toOpenAiSchema(a).toString(), Tools.toOpenAiSchema(b).toString())
        fun remote(vararg keys: String): Tools.Spec {
            val props = JSONObject()
            keys.forEach { props.put(it, JSONObject().put("type", "string")) }
            return Tools.mcpToolToSpec(
                McpTool("id", "local", "query", "", JSONObject().put("properties", props)),
                McpServerConfig("id", "local", url = "https://test")
            )
        }
        assertEquals(listOf("city", "day"), remote("day", "city").params.map { it.name })
        assertEquals(Tools.toPromptSpec(listOf(remote("city", "day"))),
            Tools.toPromptSpec(listOf(remote("day", "city"))))
    }

    @Test fun compactPromptKeepsCustomTextAndSafety() {
        assertEquals(DEFAULT_SYSTEM_PROMPT, config.effectiveSystemPrompt)
        val fast = config.copy(fastMode = true)
        assertTrue(fast.effectiveSystemPrompt.length < config.effectiveSystemPrompt.length)
        assertTrue(fast.effectiveSystemPrompt.contains("确认"))
        assertEquals("自定义", fast.copy(systemPrompt = "自定义").effectiveSystemPrompt)
    }

    @Test fun warmOnlyEnabledExternalHosts() {
        assertNull(ConnectionWarmup.host(config))
        val warm = config.copy(prewarm = true)
        assertEquals("model.test", ConnectionWarmup.host(warm))
        assertNull(ConnectionWarmup.host(warm.copy(enabled = false)))
        assertNull(ConnectionWarmup.host(warm.copy(provider = "official")))
        assertNull(ConnectionWarmup.host(warm.copy(apiKey = "")))
        assertNull(ConnectionWarmup.host(warm.copy(endpoint = "file:///tmp/test")))
    }

    @Test fun localAnswerRespectsToolSwitchesAndInvalidReadings() {
        fun time(c: AiConfig) = LocalAnswers.read(SimpleQuery.TIME, c, null) { true }
        assertNull(time(config))
        val local = config.copy(localAnswers = true)
        assertNotNull(time(local))
        assertNull(time(local.copy(enabledTools = Tools.NONE)))
        assertNull(time(local.copy(enabledTools = "device_status")))
        assertNull(time(local.copy(enabled = false)))
        assertNull(time(local.copy(provider = "official")))
        assertNull(LocalAnswers.read(SimpleQuery.BATTERY, local, null) { true })
        assertNull(LocalAnswers.batteryAnswer(-1))
        assertNull(LocalAnswers.volumeAnswer(5, 0))
        assertTrue(LocalAnswers.batteryAnswer(80)!!.contains("80%"))
        assertTrue(LocalAnswers.volumeAnswer(2, 4)!!.contains("50%"))
    }
}
