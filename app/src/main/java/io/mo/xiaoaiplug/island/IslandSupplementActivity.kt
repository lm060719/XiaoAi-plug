package io.mo.xiaoaiplug.island

import android.app.Activity
import android.app.RemoteInput
import android.content.Intent
import android.os.Bundle
import android.view.Gravity
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Toast

/**
 * 岛上的「引导」按钮/通知回复打开的紧凑输入框。
 *
 * HyperIsland 的岛 action 只支持按钮，不支持内嵌文本输入；所以这里用一个小对话框收引导要求，
 * 再通过带签名权限的广播交给正在跑步的宿主进程。
 */
class IslandSupplementActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val remote = RemoteInput.getResultsFromIntent(intent)
            ?.getCharSequence(IslandIntents.KEY_SUPPLEMENT)?.toString()?.trim().orEmpty()
        if (remote.isNotEmpty()) {
            submit(remote)
            return
        }
        setTitle("引导要求")
        val density = resources.displayMetrics.density
        val pad = (20 * density).toInt()

        val input = EditText(this).apply {
            hint = "告诉小爱要怎么调整…"
            minLines = 2
            setSingleLine(false)
        }
        val send = Button(this).apply {
            text = "发送"
            setOnClickListener {
                val text = input.text.toString().trim()
                if (text.isEmpty()) {
                    finish()
                } else {
                    submit(text)
                }
            }
        }
        val cancel = Button(this).apply {
            text = "取消"
            setOnClickListener { finish() }
        }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            addView(cancel)
            addView(send)
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
            addView(input)
            addView(row)
        }
        setContentView(root)
        window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE)
        input.requestFocus()
    }

    private fun submit(text: String) {
        // 宿主进程接收正在跑的任务引导；本模块进程接收设置页的「预览超级岛」。
        for (pkg in listOf(IslandIntents.HOST_PACKAGE, IslandIntents.SELF_PACKAGE)) {
            val intent = Intent(IslandIntents.ACTION_SUPPLEMENT_TEXT)
                .setPackage(pkg)
                .putExtra(IslandIntents.KEY_SUPPLEMENT, text)
            sendBroadcast(intent)
        }
        Toast.makeText(this, "已发送引导", Toast.LENGTH_SHORT).show()
        finish()
    }
}
