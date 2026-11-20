package io.mo.xiaoaiplug.vision

import android.content.Context
import android.net.Uri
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

    /** 由 [io.mo.xiaoaiplug.config.AiClient] 在每次对话开始时同步配置。 */
    @Volatile
    var enabled: Boolean = false

    data class Decision(
        /** 非空 = 直接拒绝，原样回给模型。 */
        val blocked: String?,
        /** 允许但没拿到敏感页保护时附在结果里的提醒。 */
        val warning: String
    )

    fun check(ctx: Context): Decision {
        if (!enabled) {
            return Decision(
                "error: 图像理解（视觉）没有开启。请用户到「配置 → 工具 → 图像理解（视觉）」打开后再试；" +
                    "这是隐私开关，默认关闭，不要反复重试，也不要用 run_shell 截屏绕过。",
                ""
            )
        }
        val bundle: Bundle? = try {
            ctx.contentResolver.call(Uri.parse("content://$AUTHORITY"), METHOD, null, null)
        } catch (t: Throwable) {
            Log.w(TAG, "vision_screen_check failed: $t")
            null
        }
        if (bundle == null) {
            return Decision(null, "注意：模块进程没有响应，敏感页面自动屏蔽这次没能生效。请确认屏幕上没有密码或验证码。")
        }
        val available = bundle.getBoolean("vision_check_available", true)
        val reason = bundle.getString("vision_check_reason").orEmpty().trim()
        return when {
            !available && reason.isNotEmpty() -> Decision(reason, "")
            !available -> Decision(
                null,
                "注意：无障碍服务未连接，敏感页面自动屏蔽这次没能生效。" +
                    "当前只靠「图像理解」开关保护，请确认屏幕上没有密码或验证码。"
            )
            else -> Decision(null, "")
        }
    }
}
