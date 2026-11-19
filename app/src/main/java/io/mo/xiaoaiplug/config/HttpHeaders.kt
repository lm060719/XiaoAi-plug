package io.mo.xiaoaiplug.config

import org.json.JSONObject
import java.net.HttpURLConnection

/**
 * 用户填写的自定义请求头。
 *
 * 两种写法都认：
 *  - 每行 `Key: Value`（值里可以再有冒号，只按第一个冒号切）
 *  - 一个 JSON 对象 `{"Key": "Value"}`
 *
 * 空行、没有冒号的行直接忽略。键保持用户写的样子，大小写由 HttpURLConnection 处理。
 */
object HttpHeaders {

    fun parse(raw: String): Map<String, String> {
        if (raw.isBlank()) return emptyMap()
        val trimmed = raw.trim()
        val map = LinkedHashMap<String, String>()
        if (trimmed.startsWith("{") && trimmed.endsWith("}")) {
            try {
                val json = JSONObject(trimmed)
                for (key in json.keys()) {
                    val name = key.trim()
                    if (name.isNotEmpty()) map[name] = json.optString(key)
                }
                return map
            } catch (_: Throwable) {
                // 不是合法 JSON 就退回按行解析，别把用户填的整段丢掉
            }
        }
        trimmed.lineSequence().forEach { line ->
            // 中文输入法下很容易打出全角冒号，两种都认
            val asciiColon = line.indexOf(':')
            val colon = if (asciiColon > 0) asciiColon else line.indexOf('：')
            if (colon > 0) {
                val name = line.substring(0, colon).trim()
                val value = line.substring(colon + 1).trim()
                if (name.isNotEmpty()) map[name] = value
            }
        }
        return map
    }

    /**
     * 把自定义头并进一组请求头，同名覆盖。
     *
     * 覆盖是有意的：服务商的固定头（Authorization / x-api-key 等）只是默认值，
     * 用户既然自己写了同名头，就按用户写的发。
     */
    fun merge(base: MutableMap<String, String>, raw: String): MutableMap<String, String> {
        base.putAll(parse(raw))
        return base
    }

    /**
     * 逐条设置请求头。HttpURLConnection 会拒绝 Host / Content-Length 这类受限头，
     * 单条失败只跳过它 —— 不能因为用户多写了一行就把整次对话打断。
     */
    fun apply(conn: HttpURLConnection, headers: Map<String, String>) {
        for ((name, value) in headers) {
            try {
                conn.setRequestProperty(name, value)
            } catch (_: Throwable) {
                // 受限头交给连接自己管理
            }
        }
    }
}
