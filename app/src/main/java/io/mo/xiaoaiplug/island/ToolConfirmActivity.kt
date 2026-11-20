package io.mo.xiaoaiplug.island

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 「询问」策略弹出的确认卡片。
 *
 * 命令由宿主进程传入；用户点「执行 / 取消」后，通过模块签名权限广播回传。
 * 30 秒不操作自动按取消处理，避免工具线程一直挂着。
 */
class ToolConfirmActivity : Activity() {

    private val handler = Handler(Looper.getMainLooper())
    private var requestId = ""
    private var answered = false
    private val timeout = Runnable { finishWith(false) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestId = intent.getStringExtra(ToolConfirmIntents.KEY_ID).orEmpty()
        if (requestId.isEmpty()) {
            finish()
            return
        }
        val command = intent.getStringExtra(ToolConfirmIntents.KEY_COMMAND).orEmpty()
        requestWindowFeature(Window.FEATURE_NO_TITLE)
        setFinishOnTouchOutside(false)
        window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        build(command)
        handler.postDelayed(timeout, 30_000L)
    }

    private fun build(command: String) {
        val density = resources.displayMetrics.density
        fun dp(value: Int) = (value * density).roundToInt()
        val pad = dp(20)

        val title = TextView(this).apply {
            text = "执行 shell 命令？"
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 18f)
            setTypeface(typeface, Typeface.BOLD)
        }
        val hint = TextView(this).apply {
            text = "小爱请求以 root 执行下面这条命令。确认后才会真正运行。"
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(Color.GRAY)
            setPadding(0, dp(8), 0, dp(10))
        }
        val commandView = TextView(this).apply {
            text = command.ifBlank { "（空命令）" }
            typeface = Typeface.MONOSPACE
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextIsSelectable(true)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            setLineSpacing(dp(2).toFloat(), 1f)
            background = GradientDrawable().apply {
                cornerRadius = dp(8).toFloat()
                setColor(Color.argb(20, 128, 128, 128))
                setStroke(dp(1), Color.argb(40, 128, 128, 128))
            }
        }
        val scroll = MaxHeightScrollView(this, dp(240)).apply {
            addView(commandView, ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ))
        }
        val timeoutHint = TextView(this).apply {
            text = "30 秒内未操作将自动取消"
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(Color.GRAY)
            setPadding(0, dp(8), 0, dp(12))
        }
        val cancel = Button(this).apply {
            text = "取消"
            setOnClickListener { finishWith(false) }
        }
        val run = Button(this).apply {
            text = "执行"
            setOnClickListener { finishWith(true) }
        }
        val buttons = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            addView(cancel, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(run, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(12)
            })
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
            addView(title)
            addView(hint)
            addView(scroll)
            addView(timeoutHint)
            addView(buttons)
        }
        setContentView(root)
        window?.setLayout((resources.displayMetrics.widthPixels * 0.9f).roundToInt(), ViewGroup.LayoutParams.WRAP_CONTENT)
    }

    private fun finishWith(allow: Boolean) {
        if (answered) return
        answered = true
        handler.removeCallbacks(timeout)
        val result = Intent(ToolConfirmIntents.ACTION_RESULT)
            .setPackage(IslandIntents.HOST_PACKAGE)
            .putExtra(ToolConfirmIntents.KEY_ID, requestId)
            .putExtra(ToolConfirmIntents.KEY_ALLOW, allow)
        sendBroadcast(result)
        finish()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        finishWith(false)
    }

    override fun onDestroy() {
        handler.removeCallbacks(timeout)
        super.onDestroy()
    }

    /** 命令可能很长，限制面板高度，内部滚动。 */
    private class MaxHeightScrollView(context: android.content.Context, private val maxPx: Int) :
        ScrollView(context) {
        init {
            isFillViewport = false
            isVerticalScrollBarEnabled = true
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val available = if (MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.UNSPECIFIED) maxPx
            else min(maxPx, MeasureSpec.getSize(heightMeasureSpec))
            super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(available, MeasureSpec.AT_MOST))
        }
    }
}
