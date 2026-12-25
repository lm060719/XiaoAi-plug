package io.mo.xiaoaiplug.vision

import io.mo.xiaoaiplug.auto.UiPolicy
import io.mo.xiaoaiplug.config.AiClient
import io.mo.xiaoaiplug.config.AiProvider
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test

class VisionGateTest {
    @Test fun missingCheckFailsClosed() {
        assertEquals(VisionGate.UNAVAILABLE, VisionGate.refusal(false, null))
        assertEquals(VisionGate.UNAVAILABLE, VisionGate.refusal(false, " "))
        assertEquals("blocked", VisionGate.refusal(true, "blocked"))
        assertNull(VisionGate.refusal(true, ""))
    }

    @Test fun verificationCodesInPlainTextAndFields() {
        listOf("您的短信验证码为 123456", "输入动态口令", "Verification code",
            "OTP", "id/otp_input", "com.example:id/sms_code").forEach {
            assertTrue(it, UiPolicy.hasVerificationCode(it))
        }
        assertFalse(UiPolicy.hasVerificationCode("订单编号 123456"))
        assertFalse(UiPolicy.hasVerificationCode(null))
    }

    @Test fun oldMarkerNeverResolvesToAnImage() {
        val marker = "剪贴板 [截图#i1 1080x1920]"
        val wire = AiProvider.Wire.ANTHROPIC
        val blocks = AiClient.toolContent(wire, "已截图", "fresh") as JSONArray
        assertEquals("fresh", blocks.getJSONObject(1).getJSONObject("source").getString("data"))
        assertEquals(marker, AiClient.toolContent(wire, marker, null))
        assertEquals(marker, AiClient.toolContent(AiProvider.Wire.OPENAI, marker, null))
        assertEquals("已截图", AiClient.toolContent(AiProvider.Wire.OPENAI, "已截图", "fresh"))
    }
}
