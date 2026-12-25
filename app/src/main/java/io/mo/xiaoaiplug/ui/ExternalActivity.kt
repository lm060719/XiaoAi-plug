package io.mo.xiaoaiplug.ui

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.widget.Toast

/** 浏览器或系统设置可能不可用，跳转失败时保留当前页面。 */
internal fun Context.openExternalActivity(intent: Intent) {
    try {
        startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    } catch (_: ActivityNotFoundException) {
        Toast.makeText(this, "没有可打开此页面的应用", Toast.LENGTH_SHORT).show()
    } catch (_: SecurityException) {
        Toast.makeText(this, "系统禁止打开此页面", Toast.LENGTH_SHORT).show()
    }
}
