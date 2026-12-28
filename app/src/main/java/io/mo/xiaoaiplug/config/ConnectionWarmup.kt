package io.mo.xiaoaiplug.config

import android.content.Context
import android.os.SystemClock
import java.net.InetAddress
import java.net.URL
import java.util.concurrent.Executors

/** 只解析域名，不向模型发送请求。后台读到的配置只用于预热，接管仍读取当时的最新权限。 */
internal object ConnectionWarmup {
    private val worker = Executors.newSingleThreadExecutor()
    private var nextCheck = 0L

    @Synchronized
    fun onResume(context: Context) {
        val now = SystemClock.elapsedRealtime()
        if (now < nextCheck) return
        nextCheck = now + 15_000
        worker.execute {
            try {
                val config = ConfigClient.readOrNull(context) ?: return@execute
                val host = host(config) ?: return@execute
                McpClient.prewarm(config.mcpServers)
                InetAddress.getAllByName(host)
            } catch (_: Exception) {
                // 预热失败不影响后续正常请求。
            }
        }
    }

    internal fun host(config: AiConfig): String? {
        if (!config.prewarm || !config.enabled || !config.isUsable ||
            config.aiProvider == AiProvider.OFFICIAL) return null
        val url = runCatching { URL(config.effectiveEndpoint) }.getOrNull() ?: return null
        return url.host.takeIf { it.isNotBlank() && url.protocol in setOf("http", "https") }
    }
}
