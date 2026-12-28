package io.mo.xiaoaiplug.config

import org.json.JSONObject

internal enum class Reasoning(val key: String, val label: String) {
    DEFAULT("", "跟随服务商"), OFF("none", "关闭"), LOW("low", "低"),
    MEDIUM("medium", "中"), HIGH("high", "高");

    companion object {
        fun rejected(code: Int, body: String): Boolean = (code == 400 || code == 422) &&
            listOf("reasoning_effort", "reasoning effort", "enable_thinking", "thinking", "output_config", "effort")
                .any { body.contains(it, ignoreCase = true) }

        fun options(provider: AiProvider) = when (provider) {
            AiProvider.SILICONFLOW -> listOf(DEFAULT, OFF)
            AiProvider.OFFICIAL -> listOf(DEFAULT)
            else -> entries
        }

        fun applyTo(body: JSONObject, provider: AiProvider, key: String) {
            val mode = options(provider).firstOrNull { it.key == key } ?: return
            if (mode == DEFAULT) return
            when (provider) {
                AiProvider.SILICONFLOW -> body.put("enable_thinking", false)
                AiProvider.ANTHROPIC -> if (mode == OFF) {
                    body.put("thinking", JSONObject().put("type", "disabled"))
                } else {
                    body.put("output_config", JSONObject().put("effort", key))
                }
                AiProvider.OPENAI, AiProvider.XAI -> body.put("reasoning_effort", key)
                AiProvider.OFFICIAL -> Unit
            }
        }
    }
}
