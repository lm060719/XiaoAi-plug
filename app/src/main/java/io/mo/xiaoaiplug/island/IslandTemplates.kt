package io.mo.xiaoaiplug.island

import android.content.Context
import android.graphics.drawable.Icon
import android.os.Bundle
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.lang.reflect.Method

/**
 * 超级岛参数模板。
 *
 * 优先反射宿主（超级小爱）自己的 IslandParamsBuilder，拿到它当前的布局 JSON；
 * 找不到就退回手写 JSON —— 宿主 7.13.x 已经换过几次混淆名，写死类名不可能一直命中。
 *
 * 只有 [buildParam] 产出的 JSON 会塞进通知的 `miui.focus.param`；字段和安装包 11.0.9 一致。
 */
object IslandTemplates {

    private const val TAG = "XiaoAiIsland"

    private val BUILDER_CANDIDATES = listOf(
        "xh1.a",
        "xh1.b",
        "com.xiaomi.voiceassistant.widget.island.IslandParamsBuilder",
        "com.xiaomi.voiceassistant.island.IslandBuilder"
    )
    private val ICON_CANDIDATES = listOf(
        "gp1.c",
        "gp1.b",
        "com.xiaomi.voiceassistant.widget.island.IslandActionIcons"
    )

    private class Builder(
        val instance: Any,
        val focus: Method,
        val large: Method,
        val small: Method,
        val build: Method,
        val icons: Method?
    )

    private var cached: Builder? = null
    private var exhausted = false
    @Volatile
    var lastProbe: String = "未探测"
        private set

    fun buildParam(
        context: Context,
        title: String,
        text: String,
        progress: Int = -1,
        stopAction: Boolean = false,
        supplementAction: Boolean = false
    ): String {
        val interactive = stopAction || supplementAction
        val builder = resolve(context)
        if (builder != null) {
            try {
                val focus = builder.focus.invoke(builder.instance, title, "") as String
                val large = builder.large.invoke(builder.instance, title, "") as String
                val small = builder.small.invoke(builder.instance) as String
                val json = JSONObject(builder.build.invoke(builder.instance, title, focus, large, small) as String)
                json.optJSONObject("param_v2")?.let { p ->
                    p.put("content", text)
                    p.optJSONObject("imageTextInfoRight")?.optJSONObject("textInfo")?.put("title", text)
                    p.put("islandFirstFloat", interactive)
                    p.put("enableFloat", false)
                    if (progress >= 0) p.put("progressInfo", JSONObject().put("progress", progress))
                    val actions = actionsJson(stopAction, supplementAction)
                    if (actions.length() > 0) p.put("actions", actions) else p.remove("actions")
                }
                return json.toString()
            } catch (t: Throwable) {
                Log.w(TAG, "native island template failed: ${t.message}")
            }
        }
        return fallbackParam(title, text, progress, stopAction, supplementAction)
    }

    fun iconBundle(context: Context): Bundle {
        val builder = resolve(context)
        if (builder?.icons != null) {
            try {
                val bundle = builder.icons.invoke(builder.instance, context) as? Bundle
                if (bundle != null && bundle.size() > 0) return bundle
            } catch (t: Throwable) {
                Log.w(TAG, "native island icons failed: ${t.message}")
            }
        }
        nativeIconCandidates(context)?.let { return it }
        return fallbackIcons(context)
    }

    fun fallbackIcons(context: Context): Bundle {
        val out = Bundle()
        val icon = context.applicationInfo?.icon ?: 0
        if (icon == 0) return out
        val drawable = Icon.createWithResource(context, icon)
        out.putParcelable("miui.focus.pic_ticker", drawable)
        out.putParcelable("miui.focus.pic_aod", drawable)
        out.putParcelable("miui.focus.pic_start", drawable)
        out.putParcelable("miui.focus.pic_imageText", drawable)
        // 岛上的「停止 / 补充」按钮图标；没有宿主图标时用应用图标顶上
        out.putParcelable("miui.focus.pic_action_close", drawable)
        out.putParcelable("miui.focus.pic_action_close_dark", drawable)
        return out
    }

    fun describe(): String = lastProbe

    private fun resolve(context: Context): Builder? {
        cached?.let { return it }
        if (exhausted) return null
        val loader = context.applicationContext?.classLoader ?: context.classLoader
        for (name in BUILDER_CANDIDATES) {
            try {
                val cls = Class.forName(name, false, loader)
                val ctor = cls.getDeclaredConstructor(Context::class.java).apply { isAccessible = true }
                val instance = ctor.newInstance(context.applicationContext ?: context)
                val focus = methodOrNull(cls, "getFocusNotificationTemplateJson", String::class.java, String::class.java)
                val large = methodOrNull(cls, "getLargeIslandJson", String::class.java, String::class.java)
                val small = methodOrNull(cls, "getSmallIslandJson")
                val build = methodOrNull(
                    cls, "buildJsonParams",
                    String::class.java, String::class.java, String::class.java, String::class.java
                )
                val icons = methodOrNull(cls, "getIconResource", Context::class.java)
                if (focus != null && large != null && small != null && build != null) {
                    val builder = Builder(instance, focus, large, small, build, icons)
                    cached = builder
                    lastProbe = "原生模板 · $name"
                    Log.i(TAG, "island templates: $name")
                    return builder
                }
            } catch (_: Throwable) {
                // 换下一个候选
            }
        }
        exhausted = true
        lastProbe = "手写 JSON（原生模板未命中）"
        Log.i(TAG, "island templates unavailable, fallback to hand-written json")
        return null
    }

    private fun nativeIconCandidates(context: Context): Bundle? {
        val loader = context.applicationContext?.classLoader ?: context.classLoader
        for (name in ICON_CANDIDATES) {
            try {
                val cls = Class.forName(name, false, loader)
                val method = methodOrNull(cls, "getIconResource", Context::class.java) ?: continue
                val instance = cls.getDeclaredConstructor().apply { isAccessible = true }
                    .newInstance()
                val bundle = method.invoke(instance, context) as? Bundle
                if (bundle != null && bundle.size() > 0) return bundle
            } catch (_: Throwable) {
                // 换下一个
            }
        }
        return null
    }

    private fun methodOrNull(cls: Class<*>, name: String, vararg types: Class<*>): Method? = try {
        cls.getMethod(name, *types).apply { isAccessible = true }
    } catch (_: Throwable) {
        try {
            cls.getDeclaredMethod(name, *types).apply { isAccessible = true }
        } catch (_: Throwable) {
            null
        }
    }

    /** 宿主模板不可用时的兜底布局。字段照抄安装包 11.0.9 的 fallback JSON。 */
    fun fallbackParam(
        title: String,
        text: String,
        progress: Int,
        stopAction: Boolean,
        supplementAction: Boolean = false
    ): String {
        val interactive = stopAction || supplementAction
        val param = JSONObject()
        param.put("protocol", 1)
        param.put("business", "xiaoai_task")
        param.put("islandFirstFloat", interactive)
        param.put("enableFloat", false)
        param.put("updatable", true)
        param.put("filterWhenNoPermission", false)
        param.put("ticker", text.take(20))
        param.put("aodTitle", title)
        param.put(
            "baseInfo",
            JSONObject().put("type", 2).put("title", title).put("content", text)
        )
        if (progress >= 0) param.put("progressInfo", JSONObject().put("progress", progress))

        val smallArea = JSONObject().put(
            "picInfo",
            JSONObject().put("type", 1).put("pic", "miui.focus.pic_imageText")
        )
        val left = JSONObject()
            .put("type", 1)
            .put("picInfo", JSONObject().put("type", 1).put("pic", "miui.focus.pic_imageText"))
            .put("textInfo", JSONObject().put("frontTitle", "小爱").put("title", text.take(8)))
        val right = JSONObject()
            .put("type", 2)
            .put("textInfo", JSONObject().apply { if (interactive) put("title", "处理中") })
        val island = JSONObject()
            .put("islandProperty", if (interactive) 2 else 1)
            .put("smallIslandArea", smallArea)
            .put("bigIslandArea", JSONObject().put("imageTextInfoLeft", left).put("imageTextInfoRight", right))
        param.put("param_island", island)
        val actions = actionsJson(stopAction, supplementAction)
        if (actions.length() > 0) param.put("actions", actions)
        return JSONObject().put("param_v2", param).toString()
    }

    /**
     * 宿主的焦点通知/岛按 `miui.focus.action_N` 去 `miui.focus.actions` 里找对应的
     * Notification.Action；1=停止，2=引导。两个 action 的 PendingIntent 由 NativeIsland 提供。
     */
    fun actionsJson(stop: Boolean, supplement: Boolean): JSONArray {
        val actions = JSONArray()
        if (stop) actions.put(
            JSONObject()
                .put("action", "miui.focus.action_1")
                .put("type", 0)
                .put("actionTitle", "停止")
        )
        if (supplement) actions.put(
            JSONObject()
                .put("action", "miui.focus.action_2")
                .put("type", 0)
                .put("actionTitle", "引导")
        )
        return actions
    }
}
