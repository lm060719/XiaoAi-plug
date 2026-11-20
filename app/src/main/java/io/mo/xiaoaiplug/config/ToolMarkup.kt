package io.mo.xiaoaiplug.config

/**
 * 工具调用标记的统一文本处理：解析、清洗、流式显示过滤共用这一份规则。
 *
 * 这也是「思考」和「正文」的边界：思考区只显示推理，里面出现的工具标记一律不当成调用；
 * 正文里可以出现 `<tool_call>`，由 [AiClient] 解析后交给执行器。
 */
internal object ToolMarkup {

    /** 任何 `<tool_call>…</tool_call>`，不管里面是 JSON 还是 XML。 */
    private val BLOCK = Regex("<tool_call>(.*?)</tool_call>", RegexOption.DOT_MATCHES_ALL)

    private val TOOL_RESPONSE = Regex("<tool_response>.*?</tool_response>", RegexOption.DOT_MATCHES_ALL)

    // 流式过程中开标签可能只到了一半，这些前缀都不能上屏。
    private val KNOWN_OPEN = listOf(
        "<tool_call", "</tool_call", "<tool_response", "</tool_response",
        "<arguments", "</arguments", "<parameter", "</parameter", "<name", "</name"
    )

    /** 正文里所有完整工具调用块的内容。 */
    fun blocks(text: String): List<String> =
        BLOCK.findAll(text).map { it.groupValues[1].trim() }.toList()

    /**
     * 去掉正文里残留的工具标记。这是最后一道闸：不管模型用哪种方言、
     * 也不管解析有没有成功，这些标记都不能流到卡片和 TTS 上。
     */
    fun strip(text: String): String {
        var s = text
            .replace(BLOCK, "")
            .replace(TOOL_RESPONSE, "")
        // 闭合标签缺失(截断/流式没收尾)时上面的成对匹配会漏，这里把残留的开标签及其后内容也切掉
        s = s.replace(Regex("<tool_call>.*", RegexOption.DOT_MATCHES_ALL), "")
        s = s.replace(Regex("</?(tool_call|tool_response|arguments|parameter|name)[^>]*>"), "")
        return s.trim()
    }

    /**
     * 思考内容里的工具标记不展示也不执行。模型偶尔会在推理里写调用，
     * 那只是思考文本，不是正文里的动作。
     */
    fun stripFromThinking(text: String): String = strip(text)

    /**
     * 流式正文的可见部分：完整标记直接去掉；末尾还没收完的 `<tool_c` 这类残片也不上屏。
     * 只切确实像工具标记的后缀，避免把正文里的普通 `<` 吃掉。
     */
    fun visibleStream(text: String): String {
        var s = strip(text)
        val lt = s.lastIndexOf('<')
        if (lt >= 0) {
            val tail = s.substring(lt).lowercase()
            if (KNOWN_OPEN.any { it.startsWith(tail) || tail.startsWith(it) }) {
                s = s.substring(0, lt).trimEnd()
            }
        }
        return s
    }
}
