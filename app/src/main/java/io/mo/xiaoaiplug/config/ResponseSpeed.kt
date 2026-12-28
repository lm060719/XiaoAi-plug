package io.mo.xiaoaiplug.config

import org.json.JSONObject

internal fun cachedInputTokens(response: JSONObject): Int? {
    val usage = response.optJSONObject("usage")
        ?: response.optJSONObject("message")?.optJSONObject("usage") ?: return null
    val tokens = usage.optJSONObject("prompt_tokens_details")?.optInt("cached_tokens", -1)
        ?: usage.optInt("cache_read_input_tokens", usage.optInt("prompt_cache_hit_tokens", -1))
    return tokens.takeIf { it >= 0 }
}

internal const val FAST_SYSTEM_PROMPT =
    "你是本机 Android 助手，简短直接地用简体中文纯文本口语回答。只使用本轮提供的工具，优先专用工具，可并行则并行。" +
    "只在正文调用工具，思考区不写调用。以实际工具结果为准，不能编造；完成全部步骤再报告结果。" +
    "未接管时禁止改变设备状态，不得绕过权限、拒绝或确认。删除、覆盖、改权限等危险操作先说明后果并等待用户确认。"


/** 只匹配完整的单一请求。任何额外条件、指代或多任务都保留完整工具集。 */
internal enum class SimpleQuery(val tool: String, pattern: String) {
    CHAT("", "你好(?:呀|啊)?|早上好|晚上好|讲(?:个|一个)笑话|你是谁"),
    BATTERY("device_status", "(?:现在|当前)?(?:我的)?(?:手机|本机)?(?:还剩多少电(?:量)?|还有多少电(?:量)?|电量(?:是|还剩)?多少)"),
    TIME("current_time", "现在几点(?:钟|了|钟了)?|现在(?:是)?什么时间"),
    VOLUME("set_volume", "(?:当前|现在)?(?:媒体)?音量(?:是|有)?(?:多少|多大)"),
    WEATHER("weather", "(?:今天|明天)(?:本地|这里)?(?:的)?天气(?:如何|怎么样|预报)?"),
    BLUETOOTH("bluetooth_control", "蓝牙(?:打开了吗|开着吗|连接了哪些设备)"),
    STORAGE("top_storage_apps", "(?:哪些应用|哪些软件)最占(?:空间|存储空间)");

    private val matcher = Regex("(?:请问|帮我查一下|查一下)?(?:$pattern)[？?。！!]?")

    companion object {
        fun match(text: String) = entries.firstOrNull { it.matcher.matches(text.trim()) }
    }
}
