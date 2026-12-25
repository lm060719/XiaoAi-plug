package io.mo.xiaoaiplug.vision

import android.content.Context
import androidx.core.net.toUri
import android.os.Bundle
import android.util.Log

/**
 * 截图前的隐私闸。
 *
 * 开关和敏感页面判断都在**模块进程**里做：无障碍服务只在那儿运行，
 * 小爱进程里的工具通过 ConfigProvider 问一句「现在能截吗」。
 */
object VisionGate {

    private const val TAG = "XiaoAiVision"
    private const val AUTHORITY = "io.mo.xiaoaiplug.config"
    private const val METHOD = "vision_screen_check"

    const val UNAVAILABLE = "error: 无法完成敏感页面检查，已拒绝截图。请检查模块和无障碍服务。"

    internal fun refusal(available: Boolean, reason: String?): String? =
        reason?.trim()?.takeIf { it.isNotEmpty() } ?: UNAVAILABLE.takeUnless { available }

    fun check(ctx: Context): String? {
        val bundle: Bundle? = try {
            ctx.contentResolver.call("content://$AUTHORITY".toUri(), METHOD, null, null)
        } catch (t: Throwable) {
            Log.w(TAG, "vision_screen_check failed: $t")
            null
        }
        return refusal(
            bundle?.getBoolean("vision_check_available", false) == true,
            bundle?.getString("vision_check_reason")
        )
    }
}
