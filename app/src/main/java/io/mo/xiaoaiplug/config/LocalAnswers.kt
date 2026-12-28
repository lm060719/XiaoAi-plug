package io.mo.xiaoaiplug.config

import android.content.Context
import android.media.AudioManager
import android.os.BatteryManager
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

internal object LocalAnswers {
    fun read(query: SimpleQuery, config: AiConfig, ctx: Context?, allowMutating: () -> Boolean): String? {
        if (!config.localAnswers || !config.enabled || !config.isUsable ||
            config.aiProvider == AiProvider.OFFICIAL || !Tools.isEnabled(config.enabledTools, query.tool)) return null
        return runCatching {
            when (query) {
                SimpleQuery.TIME -> SimpleDateFormat("现在是HH点mm分。", Locale.CHINA).format(Date())
                SimpleQuery.BATTERY -> {
                    val battery = ctx?.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager ?: return null
                    batteryAnswer(battery.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY))
                }
                SimpleQuery.VOLUME -> {
                    // set_volume 的现有权限策略要求已接管，读音量也遵守该策略。
                    if (!allowMutating()) return null
                    val audio = ctx?.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return null
                    volumeAnswer(audio.getStreamVolume(AudioManager.STREAM_MUSIC),
                        audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC))
                }
                else -> null
            }
        }.getOrNull()
    }

    fun batteryAnswer(level: Int) = if (level in 0..100) "手机剩余电量为$level%。" else null
    fun volumeAnswer(level: Int, max: Int) =
        if (max > 0 && level in 0..max) "当前媒体音量为${level * 100L / max}%。" else null
}
