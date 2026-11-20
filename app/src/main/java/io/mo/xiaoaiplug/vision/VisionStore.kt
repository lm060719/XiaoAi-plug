package io.mo.xiaoaiplug.vision

/**
 * 截图在内存里的短期存放。
 *
 * 工具结果只带一个很短的标记 `[截图#id 宽x高]`，真正的 base64 放这里 ——
 * 否则同一张图会同时出现在 tool 消息、日志和下一轮上下文里，日志页会变成一堵 base64 墙。
 *
 * 只活在小爱进程内存里，30 分钟或超过 8 张就淘汰；进程被杀后自动清空。
 */
object VisionStore {

    private const val TTL_MS = 30 * 60 * 1000L
    private const val MAX_ENTRIES = 8

    private data class Entry(val base64: String, val at: Long)

    private val entries = LinkedHashMap<String, Entry>()
    private var seq = 0

    /** 工具结果里的截图标记。id 只含小写字母和数字，避免和正文里的其它方括号冲突。 */
    private val MARKER = Regex("\\[截图#([a-z0-9]+) [^\\]]*]")

    fun extractIds(text: String): List<String> =
        MARKER.findAll(text).mapNotNull { it.groupValues.getOrNull(1) }.distinct().toList()

    @Synchronized
    fun put(base64: String, now: Long = System.currentTimeMillis()): String {
        val id = "i" + (++seq).toString(36)
        entries[id] = Entry(base64, now)
        prune(now)
        return id
    }

    @Synchronized
    fun get(id: String, now: Long = System.currentTimeMillis()): String? {
        val entry = entries[id] ?: return null
        if (now - entry.at > TTL_MS) {
            entries.remove(id)
            return null
        }
        return entry.base64
    }

    @Synchronized
    fun clear() = entries.clear()

    private fun prune(now: Long) {
        entries.entries.removeAll { now - it.value.at > TTL_MS }
        while (entries.size > MAX_ENTRIES) {
            val oldest = entries.keys.firstOrNull() ?: break
            entries.remove(oldest)
        }
    }
}
