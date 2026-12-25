package io.mo.xiaoaiplug.auto

import android.accessibilityservice.AccessibilityService
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Rect
import android.icu.text.Transliterator
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import io.mo.xiaoaiplug.vision.VisionGate

/**
 * 无障碍服务:代替用户操作别的应用的界面。
 *
 * 存在的理由:小爱做不了"给某人发微信说某话"(它只会答"暂不支持微信双开"),
 * 而我们的模型手里只有 launch_app —— 最多把微信拉起来。要真的发出去,
 * 只能遍历控件树、找输入框、注入文本、点发送。
 *
 * 跨进程关系:Hook 跑在小爱进程里,本服务跑在模块自己的进程。
 * 两边通过 ConfigProvider.call() 通信(见 ConfigProvider 里的 METHOD_UI_*)。
 * 因为 Provider 和本服务同进程,这里用一个静态实例引用就够了。
 *
 * **只对微信生效**(见 res/xml/ui_auto_service.xml 的 packageNames):
 * 无障碍服务能看到它被授权的所有应用的全部界面内容,范围能小就小。
 */
class UiAutoService : AccessibilityService() {

    /**
     * 汉字转拉丁(带声调)的 ICU 实例。`Latin-ASCII` 那一段把声调符号去掉,
     * 免得取到的"首字母"是个带调的字符(ǎ 之类)。构造一次复用。
     */
    private val han2latin: Transliterator? by lazy {
        runCatching { Transliterator.getInstance("Han-Latin; Latin-ASCII") }
            .onFailure { Log.w(TAG, "ICU Han-Latin 不可用,发消息将只用全名搜索", it) }
            .getOrNull()
    }

    companion object {
        private const val TAG = "XiaoAiProbe"

        /**
         * 微信搜索结果页的分区标题。它们和联系人行长得一样(都是短文本、都有可点击祖先,
         * 真机 dump 确认过 clickable 分不开),只能按名字排除。
         *
         * **只用于拼错误文案里的候选列表**,不参与任何匹配决策 —— 所以微信哪天改了
         * 标题措辞,最坏也就是候选列表多两行噪音,不会导致发错人或发不出去。
         */
        private val SECTION_HEADERS = setOf(
            "最常使用", "功能", "联系人", "群聊", "聊天记录", "公众号", "朋友圈", "收藏", "小程序"
        )
        const val WECHAT = "com.tencent.mm"
        const val VOICE_ASSIST = "com.miui.voiceassist"
        const val SELF_PKG = "io.mo.xiaoaiplug"

        /** 一张快照最多列多少个控件。每项约 50 字,80 项正好在工具输出上限(6000 字)以内。 */
        private const val MAX_UI_ELEMENTS = 80

        @Volatile
        var instance: UiAutoService? = null
            private set

        fun isRunning(): Boolean = instance != null
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        Log.i(TAG, "UiAutoService connected")
    }

    override fun onDestroy() {
        instance = null
        Log.i(TAG, "UiAutoService destroyed")
        super.onDestroy()
    }

    // 我们是主动驱动型的,不靠事件推动;事件流只用来等界面稳定。
    @Volatile
    private var lastEventAt = 0L

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        lastEventAt = SystemClock.uptimeMillis()
    }

    override fun onInterrupt() {}

    // ------------------------------------------------------------ 侦察用

    /**
     * 打印当前窗口的控件树。用来搞清楚微信这一版的真实结构,不靠猜 id。
     *
     * **默认不返回文本内容**,只给结构(类名/资源 id/可点可编辑/文本长度)。
     * 教训:调试时把这棵树整个捞出来看,结果连着聊天记录一起捞了 ——
     * 文件传输助手里存着 API key,直接进了日志和调试输出。
     * 界面文本天然就是用户的隐私数据,默认就该是脱敏的。
     * 真要看内容时显式传 `revealText = true`,并且自己清楚代价。
     */
    fun dumpTree(maxDepth: Int = 40, revealText: Boolean = false): String {
        val root = rootInActiveWindow ?: return "(no active window; 服务没连上或当前无窗口)"
        val sb = StringBuilder()
        sb.append("pkg=").append(root.packageName)
        if (!revealText) sb.append("  (文本已脱敏,只显示长度)")
        sb.append('\n')
        dumpNode(root, 0, maxDepth, revealText, sb)
        return sb.toString()
    }

    /**
     * 提取**前台应用**界面的可读文本(给 get_screen_content 用)。
     *
     * 不能用 rootInActiveWindow:小爱唤起时它自己的悬浮窗常常就是活动窗口,取到的是小爱的界面。
     * getWindows()(需 flagRetrieveInteractiveWindows,已在 ui_auto_service.xml 里开)列出所有
     * 交互窗口,按 layer 从高到低挑第一个**非助手、非本模块、非 systemui** 的正经应用窗口。
     *
     * 前提:服务作用域必须覆盖目标应用 —— ui_auto_service.xml 已去掉 packageNames 限制、放开到全部应用。
     */
    fun dumpForegroundApp(reveal: Boolean): String {
        val root = foregroundRoot()
            ?: return "(no active window; 无障碍服务没连上或当前无窗口)"
        val sb = StringBuilder()
        sb.append("pkg=").append(root.packageName).append('\n')
        extractText(root, sb, reveal)
        return if (sb.length <= 24)
            "(当前页面没有可提取的文本，可能是纯图像/游戏画面) pkg=${root.packageName}"
        else sb.toString()
    }

    /** 只收有文本/描述的节点,按出现顺序拼成可读文本行。脱敏时只给字数(同 dumpTree 的隐私约定)。 */
    private fun extractText(node: AccessibilityNodeInfo?, sb: StringBuilder, reveal: Boolean) {
        if (node == null) return
        val t = node.text?.toString()?.trim()
        if (!t.isNullOrBlank()) {
            if (reveal) sb.append(t).append('\n') else sb.append("[").append(t.length).append("字]\n")
        }
        for (i in 0 until node.childCount) extractText(node.getChild(i), sb, reveal)
    }

    private fun dumpNode(
        node: AccessibilityNodeInfo?, depth: Int, maxDepth: Int,
        revealText: Boolean, sb: StringBuilder
    ) {
        if (node == null || depth > maxDepth) return
        repeat(depth) { sb.append("  ") }
        sb.append(node.className?.toString()?.substringAfterLast('.') ?: "?")
        node.viewIdResourceName?.let { sb.append(" #").append(it.substringAfterLast('/')) }
        node.text?.takeIf { it.isNotBlank() }?.let {
            if (revealText) sb.append(" text=\"").append(it).append('"')
            else sb.append(" text[").append(it.length).append("字]")
        }
        // desc 通常是"搜索""返回"这类固定 UI 标签,是我们定位控件的主要依据,
        // 但也可能是"与XXX的对话",同样脱敏。
        node.contentDescription?.takeIf { it.isNotBlank() }?.let {
            if (revealText || it.length <= 6) sb.append(" desc=\"").append(it).append('"')
            else sb.append(" desc[").append(it.length).append("字]")
        }
        if (node.isClickable) sb.append(" [click]")
        if (node.isEditable) sb.append(" [edit]")
        sb.append('\n')
        for (i in 0 until node.childCount) dumpNode(node.getChild(i), depth + 1, maxDepth, revealText, sb)
    }

    // ------------------------------------------------------------ 通用节点操作

    /**
     * 轮询直到找到满足条件的节点,或超时。
     *
     * **不要用"等界面空闲"来代替它。** 早先的 waitIdle 是这么写的:
     *   `if (now - lastEventAt > quietMs) return true`
     * 点击之后 lastEventAt 还停在点击**之前**,于是"已经安静 400ms"当场成立,
     * 一秒都没等就返回了,拿到的还是旧页面的控件树 —— 现象是"没找到搜索输入框",
     * 而事后 dump 明明能看到那个 EditText。
     * 轮询目标节点没有这个歧义:找到才算数,找不到就是真没有。
     */
    private fun waitForNode(
        timeoutMs: Long = 6000,
        pred: (AccessibilityNodeInfo) -> Boolean
    ): AccessibilityNodeInfo? {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        while (SystemClock.uptimeMillis() < deadline) {
            findAll(rootInActiveWindow) { pred(it) }.firstOrNull()?.let { return it }
            Thread.sleep(120)
        }
        return null
    }

    /** 轮询直到条件**不再**成立(比如等旧页面消失),或超时。 */
    private fun waitUntilGone(timeoutMs: Long = 3000, pred: (AccessibilityNodeInfo) -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        while (SystemClock.uptimeMillis() < deadline) {
            if (findAll(rootInActiveWindow) { pred(it) }.isEmpty()) return
            Thread.sleep(120)
        }
    }

    private fun findAll(
        root: AccessibilityNodeInfo?,
        limit: Int = 400,
        pred: (AccessibilityNodeInfo) -> Boolean
    ): List<AccessibilityNodeInfo> {
        val out = ArrayList<AccessibilityNodeInfo>()
        val stack = ArrayDeque<AccessibilityNodeInfo>()
        root?.let { stack.addLast(it) }
        var seen = 0
        while (stack.isNotEmpty() && out.size < limit && seen < 5000) {
            val n = stack.removeLast()
            seen++
            if (pred(n)) out.add(n)
            for (i in 0 until n.childCount) n.getChild(i)?.let { stack.addLast(it) }
        }
        return out
    }

    /** 从节点自身往上找第一个可点击的祖先 —— 列表项的文字本身通常不可点。 */
    private fun clickableSelfOrAncestor(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        var n = node
        var hops = 0
        while (n != null && hops < 8) {
            if (n.isClickable) return n
            n = n.parent
            hops++
        }
        return null
    }

    private fun click(node: AccessibilityNodeInfo?): Boolean {
        val target = clickableSelfOrAncestor(node) ?: return false
        return target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
    }

    // ------------------------------------------------------------ 通用界面操作(ui_observe / ui_act)

    /** 一次快照:编号 i 对应 nodes[i]。编号只在这一张快照里有效,界面一变就作废。 */
    private class Snapshot(
        val id: Int,
        val pkg: String,
        val nodes: List<AccessibilityNodeInfo>,
        val elements: List<UiPolicy.Element>,
        val truncated: Boolean
    )

    // observe / act 串行:两个工具调用并行时,别让一个的快照把另一个的编号顶掉。
    private val uiLock = Any()
    private var lastSnapshot: Snapshot? = null
    private var snapshotSeq = 0

    /**
     * 前台应用窗口的根:跳过小爱的悬浮窗、本模块和 systemui,理由见 [dumpForegroundApp]。
     * MIUI 的 systemui 插件(`miui.systemui.plugin`,小爱悬浮球就挂在它上面)也得跳:
     * 真机上坐标点击点到悬浮层后,快照就被它顶成了前台。
     */
    private fun foregroundRoot(): AccessibilityNodeInfo? = (windows ?: emptyList())
        .sortedByDescending { it.layer }
        .mapNotNull { it.root }
        .firstOrNull { isAppWindow(it.packageName?.toString()) }
        ?: rootInActiveWindow

    private fun isAppWindow(p: String?): Boolean =
        p != null && p != VOICE_ASSIST && p != SELF_PKG &&
            !p.startsWith("com.android.systemui") && !p.startsWith("miui.systemui")

    /** 同一棵树检查包名、密码和验证码。节点读取不完整时拒绝截图。 */
    fun screenshotRefusal(): String? {
        val root = foregroundRoot() ?: return VisionGate.UNAVAILABLE
        val pkg = root.packageName?.toString()?.takeIf { it.isNotBlank() } ?: return VisionGate.UNAVAILABLE
        if (UiPolicy.isSensitivePackage(pkg)) return UiPolicy.sensitiveAppRefusal(pkg)
        return inspectScreen(root, 0)
    }

    private fun inspectScreen(node: AccessibilityNodeInfo, depth: Int): String? {
        if (depth > 40) return VisionGate.UNAVAILABLE
        if (node.isPassword) return "error: 当前页面有密码框，已拦截截图。"
        if (UiPolicy.hasVerificationCode(node.text) || UiPolicy.hasVerificationCode(node.hintText) ||
            UiPolicy.hasVerificationCode(node.contentDescription) || UiPolicy.hasVerificationCode(node.viewIdResourceName)
        ) return "error: 当前页面可能包含验证码，已拦截截图。"
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: return VisionGate.UNAVAILABLE
            inspectScreen(child, depth + 1)?.let { return it }
        }
        return null
    }

    /** 小爱的对话窗此刻是否压在最上面(坐标点击会点到它身上)。 */
    private fun assistantOverlayOnTop(): Boolean =
        (windows ?: emptyList()).maxByOrNull { it.layer }?.root?.packageName == VOICE_ASSIST

    /**
     * 控件是否在屏幕上。不能只信 isVisibleToUser:真机上小爱对话窗盖着时,设置页的列表项
     * 全被报成不可见,快照里只剩一个"可滚动区域",关掉对话窗才恢复。有实际面积就算。
     */
    private fun onScreen(n: AccessibilityNodeInfo, r: Rect): Boolean {
        if (n.isVisibleToUser) return true
        n.getBoundsInScreen(r)
        return r.width() > 0 && r.height() > 0 && r.right > 0 && r.bottom > 0
    }

    fun observe(): String = synchronized(uiLock) {
        val snap = takeSnapshot() ?: return "error: 拿不到前台窗口，无障碍服务可能没连上"
        UiPolicy.formatSnapshot(snap.id, snap.pkg, snap.elements, snap.truncated)
    }

    private fun takeSnapshot(): Snapshot? {
        val root = foregroundRoot() ?: return null
        val nodes = ArrayList<AccessibilityNodeInfo>()
        val elements = ArrayList<UiPolicy.Element>()
        var truncated = false
        val bounds = Rect()

        // 可点击容器(列表项、卡片)的文字子节点已经拼进容器的标签里,不再单列;
        // 但容器里另有可交互的子控件(列表项里的开关)照样列出来。
        fun visit(n: AccessibilityNodeInfo?, depth: Int, underClickable: Boolean) {
            if (n == null || depth > 40 || !onScreen(n, bounds)) return
            if (nodes.size >= MAX_UI_ELEMENTS) { truncated = true; return }
            val interactive = n.isClickable || n.isEditable || n.isScrollable || n.isCheckable
            val own = ownText(n)
            if (interactive || (own.isNotEmpty() && !underClickable)) {
                nodes.add(n)
                elements.add(elementOf(n, own))
            }
            val clickableContainer = n.isClickable && !n.isScrollable && !n.isEditable
            for (i in 0 until n.childCount) visit(n.getChild(i), depth + 1, underClickable || clickableContainer)
        }
        visit(root, 0, false)
        val snap = Snapshot(++snapshotSeq, root.packageName?.toString().orEmpty(), nodes, elements, truncated)
        lastSnapshot = snap
        return snap
    }

    private fun ownText(n: AccessibilityNodeInfo): String =
        (n.text?.toString()?.takeIf { it.isNotBlank() } ?: n.contentDescription?.toString()).orEmpty().trim()

    /** 子孙节点的文字拼起来,给"自己没字的按钮 / 列表项"当标签。 */
    private fun childText(n: AccessibilityNodeInfo, depth: Int = 0): String {
        if (depth > 4) return ""
        val parts = ArrayList<String>()
        for (i in 0 until n.childCount) {
            val c = n.getChild(i) ?: continue
            val t = ownText(c)
            if (t.isNotEmpty()) parts.add(t) else childText(c, depth + 1).takeIf { it.isNotEmpty() }?.let(parts::add)
            if (parts.sumOf { it.length } > 60) break
        }
        return parts.joinToString(" ")
    }

    private fun elementOf(n: AccessibilityNodeInfo, own: String): UiPolicy.Element {
        val kind = UiPolicy.kindOf(n.isEditable, n.isCheckable, n.isScrollable, n.isClickable)
        return when {
            n.isEditable -> {
                val hint = n.hintText?.toString().orEmpty()
                val value = n.text?.toString().orEmpty().takeIf { it != hint }.orEmpty()
                val label = UiPolicy.cleanLabel(hint.ifBlank { n.contentDescription?.toString() })
                val state = when {
                    n.isPassword -> "密码框"
                    value.isNotBlank() -> "已填: " + UiPolicy.cleanLabel(value, 30)
                    else -> ""
                }
                UiPolicy.Element(kind, label, state)
            }
            n.isCheckable -> {
                val state = when (AccessibilityNodeInfoCompat.wrap(n).checked) {
                    AccessibilityNodeInfoCompat.CHECKED_STATE_TRUE -> "已开"
                    AccessibilityNodeInfoCompat.CHECKED_STATE_PARTIAL -> "部分选中"
                    else -> "已关"
                }
                UiPolicy.Element(kind, UiPolicy.cleanLabel(own.ifEmpty { childText(n) }), state)
            }
            // 可滚动区域不拼子项文字:它的子项会各自列出,拼进来只会让"按文字找蓝牙"
            // 匹配到整块列表(真机上就是这样点到了列表中间、按坐标点在了小爱悬浮层上)。
            n.isScrollable -> UiPolicy.Element(kind, UiPolicy.cleanLabel(own.ifEmpty { idLabel(n) }))
            else -> UiPolicy.Element(kind, UiPolicy.cleanLabel(own.ifEmpty { childText(n) }.ifEmpty { idLabel(n) }))
        }
    }

    /** 没有任何文字的控件(相册的照片格子之类)退而用资源 id 当标签,至少让模型分得清是什么。 */
    private fun idLabel(n: AccessibilityNodeInfo): String =
        n.viewIdResourceName?.substringAfterLast('/')?.let { "#$it" }.orEmpty()

    /**
     * 执行一个界面动作,返回结果 + 动作后的新快照(省一轮"再看一眼"的模型往返)。
     *
     * 定位目标三选一:[index](配 [snapshotId],必须是最新快照)、[target](按标签文字找)、
     * 都不给时 input 用当前焦点输入框、scroll 用第一个可滚动区域。
     *
     * 点击优先走无障碍节点动作 —— 小爱的对话窗是盖在上面的悬浮层,坐标点击会点到它身上;
     * 节点动作直达目标窗口,不受遮挡。节点不可点时才退回 root 的 input tap。
     */
    fun act(action: String, index: Int, snapshotId: Int, target: String, text: String, direction: String): String =
        synchronized(uiLock) {
            val t0 = SystemClock.uptimeMillis()
            val done: String = when (action) {
                "back" -> { performGlobalAction(GLOBAL_ACTION_BACK); "已按返回键" }
                "home" -> { performGlobalAction(GLOBAL_ACTION_HOME); "已回到桌面" }
                "wait" -> {
                    Thread.sleep(text.toLongOrNull()?.coerceIn(200, 3000) ?: 1000)
                    "已等待"
                }
                "tap", "input", "scroll" -> {
                    val fgPkg = foregroundRoot()?.packageName?.toString().orEmpty()
                    if (UiPolicy.isSensitivePackage(fgPkg)) return UiPolicy.sensitiveAppRefusal(fgPkg)
                    val (node, label) = resolveTarget(action, index, snapshotId, target)
                        ?: return lastFailure
                    when (action) {
                        "tap" -> tapNode(node, label)
                        "input" -> inputInto(node, text)
                        else -> scrollNode(node, direction)
                    } ?: return lastFailure
                }
                else -> return "error: 未知动作 \"$action\"，可选 tap / input / scroll / back / home / wait"
            }
            settleAfter(t0)
            val snap = takeSnapshot()
            done + "\n\n" + (snap?.let { UiPolicy.formatSnapshot(it.id, it.pkg, it.elements, it.truncated) }
                ?: "(拿不到新界面)")
        }

    // resolveTarget / tapNode 等失败时把理由放这里,由 act 原样返回(只在 uiLock 内读写)。
    private var lastFailure = ""

    private fun <T> fail(msg: String): T? {
        lastFailure = msg
        return null
    }

    private fun resolveTarget(
        action: String, index: Int, snapshotId: Int, target: String
    ): Pair<AccessibilityNodeInfo, String>? {
        if (index >= 0) {
            val snap = lastSnapshot
            if (snap == null || snap.id != snapshotId) {
                return fail("error: 快照 #$snapshotId 已过期(最新是 #${snap?.id ?: "无"})，界面可能变了。" +
                    "请用最新快照里的编号，或先 ui_observe。")
            }
            if (index >= snap.nodes.size) return fail("error: 快照 #${snap.id} 里没有编号 $index(共 ${snap.nodes.size} 项)")
            val node = snap.nodes[index]
            if (!node.refresh()) return fail("error: 编号 $index 的控件已经不在界面上了，请重新 ui_observe")
            if (UiPolicy.isSensitivePackage(snap.pkg)) return fail(UiPolicy.sensitiveAppRefusal(snap.pkg))
            return node to snap.elements[index].label
        }
        val snap = takeSnapshot() ?: return fail("error: 拿不到前台窗口")
        val pool = snap.elements.indices.filter {
            when (action) {
                "input" -> snap.nodes[it].isEditable
                "scroll" -> snap.nodes[it].isScrollable
                // 按文字点时不考虑可滚动区域:它是容器,点它没有意义
                else -> !snap.nodes[it].isScrollable
            }
        }
        if (target.isBlank()) {
            val pick = when (action) {
                "input" -> pool.firstOrNull { snap.nodes[it].isFocused } ?: pool.singleOrNull()
                "scroll" -> pool.firstOrNull()
                else -> null
            } ?: return fail("error: 没指定目标。请传 index(配 snapshot)或 target 文字。" +
                if (action == "input" && pool.size > 1) "当前有 ${pool.size} 个输入框。" else "")
            return snap.nodes[pick] to snap.elements[pick].label
        }
        val exact = pool.filter { snap.elements[it].label == target }
        val hits = exact.ifEmpty { pool.filter { snap.elements[it].label.contains(target, ignoreCase = true) } }
        return when (hits.size) {
            0 -> fail("error: 当前界面没找到「$target」。\n\n" +
                UiPolicy.formatSnapshot(snap.id, snap.pkg, snap.elements, snap.truncated))
            1 -> snap.nodes[hits[0]] to snap.elements[hits[0]].label
            else -> fail("error: 「$target」匹配到 ${hits.size} 项，请改用编号：" +
                hits.take(8).joinToString("；") { "[$it] ${snap.elements[it].label}" } + "(快照 #${snap.id})")
        }
    }

    private fun tapNode(node: AccessibilityNodeInfo, label: String): String? {
        val clickable = clickableSelfOrAncestor(node)
        // 危险按钮按"真正会被点到的那个控件"的整体文字判:文字子节点自己可能只写着"确认",
        // 它所在的可点击容器写的才是"确认支付"。
        val whole = label + " " + clickable?.let { ownText(it) + " " + childText(it) }.orEmpty()
        if (UiPolicy.isDangerousLabel(whole)) return fail(UiPolicy.dangerousButtonRefusal(label.ifEmpty { whole }))
        if (clickable != null && clickable.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return "已点击「$label」"
        // 节点不可点(自绘控件、WebView 里的元素):按坐标点。小爱的对话窗盖着时坐标会点到它身上,
        // 先按一次 BACK 请它走,轮询等它真的消失(只按一次,理由同 sendWeChat)。
        if (assistantOverlayOnTop()) {
            performGlobalAction(GLOBAL_ACTION_BACK)
            val deadline = SystemClock.uptimeMillis() + 1500
            while (assistantOverlayOnTop() && SystemClock.uptimeMillis() < deadline) Thread.sleep(100)
            if (assistantOverlayOnTop()) return fail("error: 小爱的对话窗盖在屏幕上，坐标点击会点到它，请稍后重试")
            node.refresh()
        }
        val r = Rect()
        node.getBoundsInScreen(r)
        if (r.isEmpty) return fail("error: 「$label」既不可点击也拿不到位置")
        val ok = runCatching {
            val p = Runtime.getRuntime().exec(arrayOf("su", "-c", "input tap ${r.centerX()} ${r.centerY()}"))
            p.waitFor(5, java.util.concurrent.TimeUnit.SECONDS) && p.exitValue() == 0
        }.getOrDefault(false)
        return if (ok) "已按坐标点击「$label」(控件本身不可点，若被悬浮窗挡住可能没点中，请看新快照确认)"
        else fail("error: 「$label」不可点击，按坐标点击也失败了(需要 root)")
    }

    private fun inputInto(node: AccessibilityNodeInfo, text: String): String? {
        val edit = if (node.isEditable) node
        else findAll(node, limit = 1) { it.isEditable }.firstOrNull() ?: return fail("error: 目标不是输入框")
        if (edit.isPassword) return fail(UiPolicy.PASSWORD_REFUSAL)
        edit.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        return if (edit.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) "已输入 ${text.length} 个字"
        else fail("error: 输入失败，这个输入框不接受无障碍输入")
    }

    private fun scrollNode(node: AccessibilityNodeInfo, direction: String): String? {
        var n: AccessibilityNodeInfo? = node
        var hops = 0
        while (n != null && !n.isScrollable && hops < 8) { n = n.parent; hops++ }
        val target = n?.takeIf { it.isScrollable } ?: return fail("error: 目标及其上层都不可滚动")
        val up = direction == "up" || direction == "backward"
        val action = if (up) AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD else AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
        return if (target.performAction(action)) (if (up) "已向上滚动" else "已向下滚动")
        else fail("error: 滚不动了(可能已到${if (up) "顶" else "底"})")
    }

    /**
     * 等动作的结果上屏。**不能用"距上次事件已安静 N ms"直接判** —— 动作之前的旧事件会让它
     * 当场成立(见 [waitForNode] 上的教训)。先等动作之后出现第一条事件,再等它安静下来。
     */
    private fun settleAfter(t0: Long) {
        val deadline = t0 + 2500
        while (lastEventAt <= t0 && SystemClock.uptimeMillis() < t0 + 1200) Thread.sleep(50)
        while (SystemClock.uptimeMillis() - lastEventAt < 300 && SystemClock.uptimeMillis() < deadline) Thread.sleep(50)
    }

    /**
     * 搜索结果页里「网络搜索」区块的顶端 y —— 它**以下**的行都不是联系人。
     * 没有这个区块(结果很少时)就返回 [Int.MAX_VALUE],等于不过滤。
     *
     * 为什么需要它:微信会把搜索词本身、以及一堆网络搜索建议也渲染成非 editable 的
     * TextView,其中**可能有和联系人完全同名的**。真机 dump(搜 wjcszs):
     *   text=[文件传输助手]  id=.../odf   y=632    ← 真联系人
     *   text=[wjcszs]        id=.../ltk   y=1223   ← 搜索词回显
     *   text=[文件传输助手]  id=.../ltk   y=1397   ← 网络搜索建议,同名!
     * 于是"找 text 完全等于 contact 的第一个节点"会命中哪个纯看遍历顺序 ——
     * 实测搜「万峰吻春眠」就点中了回显那条,进了网络搜索页,把消息输进了
     * 不是聊天框的地方,最后报"没出现发送按钮"。
     *
     * 按 y 切而不是按 resource-id 认:那些 id(odf/ltk)是混淆产物,微信一升级就变 ——
     * 和 MIUI 那些类名是同一类东西,写死等于埋雷。分区标题是中文实词,稳得多。
     */
    private fun networkSectionTop(root: AccessibilityNodeInfo?): Int {
        var top = Int.MAX_VALUE
        val r = Rect()
        for (n in findAll(root) {
                val t = it.text?.toString().orEmpty()
                t == "搜索网络结果" || t.startsWith("查找账号")
            }) {
            n.getBoundsInScreen(r)
            if (r.top in 1 until top) top = r.top
        }
        return top
    }

    private sealed class ContactMatch {
        /** [exact] = 全名完全一致;false 表示是按读音(拼音首字母)认出来的。 */
        data class Found(
            val node: AccessibilityNodeInfo,
            val name: String,
            val exact: Boolean
        ) : ContactMatch()

        /** 读音相同的候选不止一个 —— 不猜,交回给用户。 */
        data class Ambiguous(val names: List<String>) : ContactMatch()

        object NotFound : ContactMatch()
    }

    /**
     * 在搜索结果里认出 [contact] 对应的那一条。
     *
     * 两级,顺序不能反:
     *  1. **全名完全相同** —— 最高置信度,有就用它。
     *  2. **拼音首字母相同** —— 容忍语音识别的同音字:说「张三」被识别成「章三」,
     *     两者首字母都是 zs,仍能认出来。这是本函数存在的理由:光把首字母输进
     *     搜索框只解决"搜得出来",认不出来照样发不了。
     *
     * 第 2 级**只在候选唯一时**才接受。通讯录里同时有「张三」和「章三」时返回
     * [ContactMatch.Ambiguous],让上层报错请用户明说 —— 发错人没法撤回,
     * 宁可失败也不赌。这是把原来"只认全名"放宽后唯一还站得住的安全边界。
     */
    private fun findContact(contact: String, timeoutMs: Long): ContactMatch {
        val wantInitials = pinyinInitials(contact)
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        var lastAmbiguous: List<String> = emptyList()
        val bounds = Rect()
        while (SystemClock.uptimeMillis() < deadline) {
            val root = rootInActiveWindow
            // 「网络搜索」区块以下的行一律不看,详见 [networkSectionTop]。
            val cutoff = networkSectionTop(root)
            // 只看**像联系人名**的短文本。搜索框自己是 editable,排掉 ——
            // 否则输入全名那次会"点中"输入框,永远进不了会话。
            val rows = findAll(root) {
                val t = it.text?.toString()
                !t.isNullOrBlank() && t.length <= 16 && it.isVisibleToUser && !it.isEditable
            }.filter {
                it.getBoundsInScreen(bounds)
                bounds.top < cutoff
            }
            rows.firstOrNull { it.text.toString() == contact }?.let {
                return ContactMatch.Found(it, contact, exact = true)
            }
            if (wantInitials.isNotBlank()) {
                val byInitials = rows.filter { pinyinInitials(it.text.toString()) == wantInitials }
                val names = byInitials.map { it.text.toString() }.distinct()
                when {
                    names.size == 1 ->
                        return ContactMatch.Found(byInitials.first(), names[0], exact = false)
                    names.size > 1 -> lastAmbiguous = names
                }
            }
            Thread.sleep(120)
        }
        return if (lastAmbiguous.isNotEmpty()) ContactMatch.Ambiguous(lastAmbiguous)
        else ContactMatch.NotFound
    }

    /**
     * 汉字 → 拼音首字母:`文件传输助手` → `wjcszs`。
     *
     * 用系统自带的 ICU(minSdk 33,android.icu 一定在),不引第三方拼音库。
     *
     * 返回空串表示"没有可用的首字母写法,别用它搜":
     *  - 名字里压根没有汉字(纯英文/数字昵称)—— 那样取首字母只会得到一个字母,
     *    搜出来一大片,不如直接用原名。
     *  - ICU 不认识这个转换 ID(理论上不会,但拿不到就退回全名,别让整条链路断掉)。
     */
    private fun pinyinInitials(name: String): String {
        val hasHan = name.any { Character.UnicodeScript.of(it.code) == Character.UnicodeScript.HAN }
        if (!hasHan) return ""
        val latin = runCatching { han2latin?.transliterate(name) }.getOrNull() ?: return ""
        // transliterate 出来是按音节用空格分开的:"wén jiàn chuán shū zhù shǒu"
        val sb = StringBuilder()
        for (syllable in latin.trim().split(Regex("\\s+"))) {
            val c = syllable.firstOrNull { it.isLetterOrDigit() } ?: continue
            sb.append(c.lowercaseChar())
        }
        return sb.toString()
    }

    /**
     * 往输入框写文本。优先 ACTION_SET_TEXT;失败退回剪贴板粘贴 ——
     * 中文没法走 `input text`(只认 ASCII),微信的自定义输入框也不一定吃 SET_TEXT。
     */
    private fun setText(node: AccessibilityNodeInfo, text: String): Boolean {
        node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        if (node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) {
            // 哪条路写进去的会影响微信有没有收到"文本变化"通知,进而影响发送键出不出来。
            // 出问题时这行日志能直接分清,省得猜。
            Log.i(TAG, "setText via ACTION_SET_TEXT")
            return true
        }

        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return false
        cm.setPrimaryClip(ClipData.newPlainText("m", text))
        Thread.sleep(120)
        val ok = node.performAction(AccessibilityNodeInfo.ACTION_PASTE)
        Log.i(TAG, "setText via clipboard PASTE, ok=$ok")
        return ok
    }

    /**
     * 屏幕上的确认。
     *
     * 动作类指令做完时,前台已经是被操作的那个应用(微信),小爱的对话界面
     * 连同我们塞进去的答案卡一起被盖掉了 —— 卡片在那种场景下**天然看不见**,
     * 不是渲染 bug。要给用户视觉反馈,只能用能浮在别的应用上面的东西。
     */
    private fun toast(msg: String) {
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            try {
                android.widget.Toast.makeText(this, msg, android.widget.Toast.LENGTH_LONG).show()
            } catch (t: Throwable) {
                Log.i(TAG, "toast failed: $t")
            }
        }
    }

    private fun findSearchButton(): AccessibilityNodeInfo? =
        findAll(rootInActiveWindow) {
            it.contentDescription?.toString() == "搜索" && it.isVisibleToUser
        }.firstOrNull()

    // ------------------------------------------------------------ 微信发消息

    /**
     * 给 [contact] 发 [text]。
     *
     * @param send true = 一路点到发送;false = 只把会话打开、正文填好,最后一下留给用户。
     *
     * 联系人匹配**要求精确**:搜索结果里必须有一条标题和 contact 完全相同。
     * 模糊匹配意味着可能把消息发给另一个人,这个错误没法撤回,宁可失败。
     */
    fun sendWeChat(contact: String, text: String, send: Boolean): String {
        // 等微信真正到前台。**不能只查一次就报错**:小爱的对话窗口会压在微信上面,
        // 刚 launch_app 完当前窗口还是 com.miui.voiceassist。真机日志里因此烧了 5 轮
        // 工具调用、23 秒 —— 模型反复 launch_app、最后自己用 run_shell 拼
        // `am start && sleep 3` 才绕过去。等它自己让出焦点就行。
        var root0 = rootInActiveWindow

        // 小爱的对话窗是**覆盖层**,这轮对话没结束它就一直压在微信上面。
        // 而对话没结束正是因为我们还在处理 —— 干等等不出来(实测干等 8 秒照样是它)。
        // 真机上是靠轮次之间的模型往返时间它才让开,那纯属运气。主动按 HOME 请它走,
        // 再把微信拉到前面。
        // 用 **BACK** 而不是 HOME:微信在这之前已经由 Tools 那边(小爱进程,有前台
        // 权限)拉起来了,就压在覆盖层底下,退一步就露出来。
        // HOME 试过,是错的 —— 它回的是桌面,而服务自己再 startActivity 会被
        // Android 的后台启动限制挡掉,结果停在 com.miui.home 干等 8 秒,
        // 整体从 18 秒退化到 29 秒。
        // **只按一次**。按完必须轮询等结果,不能睡个固定时长就重新判断:
        // 覆盖层消失要时间,400ms 后读到的往往还是旧状态,于是又补一下 BACK ——
        // 而那时微信已经露出来了,第二下就把微信退回了桌面(真机实测正是如此,
        // 结果停在 com.miui.home)。和 waitIdle 那个 bug 是同一个病根:
        // 用固定短延迟去判断一个需要时间的状态变化。
        if (root0?.packageName == VOICE_ASSIST) {
            Log.i(TAG, "assistant overlay on top, pressing BACK once")
            performGlobalAction(GLOBAL_ACTION_BACK)
        }
        root0 = rootInActiveWindow

        val deadline = SystemClock.uptimeMillis() + 8000
        while (root0?.packageName != WECHAT && SystemClock.uptimeMillis() < deadline) {
            Thread.sleep(200)
            root0 = rootInActiveWindow
        }
        if (root0 == null) return "error: 拿不到当前窗口，无障碍服务可能没连上"
        if (root0.packageName != WECHAT) {
            return "error: 等了 8 秒微信仍未到前台(当前 pkg=${root0.packageName})"
        }

        // 1. 进搜索。微信首页右上角那个放大镜 desc 是"搜索"。
        //
        // 关键:**不能假设微信停在首页**。启动微信只是把它 resume 到上次停留的页面 ——
        // 真机上就撞到过:上一轮把会话开着,再来一次时当前页是聊天窗口,里面没有
        // 搜索按钮,直接报"没找到搜索按钮"。所以找不到就按返回键往回退,
        // 每退一步重新找,直到回到首页。
        var searchBtn = findSearchButton()
        var back = 0
        while (searchBtn == null && back < 5) {
            performGlobalAction(GLOBAL_ACTION_BACK)
            back++
            searchBtn = waitForNode(2000) {
                it.contentDescription?.toString() == "搜索" && it.isVisibleToUser
            }
        }
        if (searchBtn == null) {
            return "error: 退回 $back 步仍没找到搜索按钮，当前可能不在微信主界面"
        }
        if (back > 0) Log.i(TAG, "backed out $back screens to reach WeChat home")
        if (!click(searchBtn)) return "error: 点搜索按钮失败"

        // 2+3. 往搜索框输入 → 在结果里找**完全同名**的那条。
        //
        // 先试拼音首字母(文件传输助手 → wjcszs),搜不到再用全名兜底。
        // 为什么不直接换成首字母:多音字会算错(长 cháng/zhǎng、重 chóng/zhòng、
        // 曾 zēng/céng…),ICU 只会给一个读音,和微信的索引对不上就搜不到人。
        // 兜底那一步保证最差也就退回原来的行为。
        val queries = listOf(pinyinInitials(contact), contact)
            .filter { it.isNotBlank() }.distinct()
        Log.i(TAG, "searching \"$contact\" via ${queries.joinToString(" → ")}")

        var hit: AccessibilityNodeInfo? = null
        var matchedName = contact
        var ambiguous: List<String> = emptyList()
        for ((i, q) in queries.withIndex()) {
            val searchInput = waitForNode { it.isEditable && it.isVisibleToUser }
                ?: return "error: 没找到搜索输入框"
            if (!setText(searchInput, q)) return "error: 无法写入搜索框"

            // 等的时间:最后一次给足 5 秒(和改动前一致);前面的尝试给 2.5 秒,
            // 失败了还有下一手,不值得每次都干等满。
            when (val m = findContact(contact, if (i == queries.lastIndex) 5000 else 2500)) {
                is ContactMatch.Found -> {
                    hit = m.node
                    matchedName = m.name
                    if (m.exact) {
                        Log.i(TAG, "matched \"$contact\" by query \"$q\"")
                    } else {
                        Log.i(TAG, "matched \"$contact\" -> \"${m.name}\" by initials, query \"$q\"")
                    }
                }
                is ContactMatch.Ambiguous -> ambiguous = m.names
                ContactMatch.NotFound -> Log.i(TAG, "query \"$q\" got no match for \"$contact\"")
            }
            if (hit != null) break
        }
        if (hit == null) {
            // 同音候选不止一个 → **拒绝并让用户明说**,不猜。发错人没法撤回。
            if (ambiguous.isNotEmpty()) {
                return "error: 有多个读音和「$contact」相同的联系人：${ambiguous.joinToString("、")}。" +
                        "请明确说出是哪一位，我不替你猜。"
            }
            // 列候选给模型转述,好让用户知道该怎么改口 —— 所以列的必须是**真联系人**。
            //
            // 过滤和匹配用同一套(networkSectionTop + 排除分区标题)。早先这里直接
            // findAll 没过滤,于是报错长这样:
            //   候选: 万峰吻花春眠 | 搜索网络结果
            // 「万峰吻花春眠」是我们自己刚输进搜索框的词被微信回显了一遍,把它列成
            // "候选联系人"纯属误导 —— 用户听到的是"没找到 X,候选有 X"。
            //
            // 只列**像联系人名**的短文本(≤16字)。搜索结果页同时也会显示聊天记录摘要,
            // 无差别列出来等于把聊天内容抄进日志/模型上下文。
            val root = rootInActiveWindow
            val cutoff = networkSectionTop(root)
            val b = Rect()
            val seen = findAll(root) {
                val t = it.text?.toString()
                !t.isNullOrBlank() && t.length <= 16 && it.isVisibleToUser && !it.isEditable
            }.filter {
                it.getBoundsInScreen(b)
                b.top < cutoff && it.text.toString() !in SECTION_HEADERS
            }.take(10).joinToString(" | ") { it.text.toString() }
            return "error: 搜索结果里没有叫「$contact」、也没有读音与之相同的联系人。" +
                    if (seen.isBlank()) "结果里一个联系人都没有。" else "候选: $seen"
        }
        if (!click(hit)) return "error: 点开会话失败"

        // 4. 会话页的输入框。等搜索页那个"搜索"按钮消失,确认真的换页了,
        //    否则可能又抓到搜索框。
        waitUntilGone { it.contentDescription?.toString() == "搜索" && it.isVisibleToUser }
        val msgInput = waitForNode { it.isEditable && it.isVisibleToUser }
            ?: return "error: 会话页没找到输入框"
        if (!setText(msgInput, text)) return "error: 无法写入消息内容"

        // 按读音认出来的要**说清楚**:用户说的名字和实际发给谁不是一个写法,
        // 这是替他做的判断,不能悄悄咽下去 —— 模型会把这句念给用户听。
        val who = if (matchedName == contact) "「$contact」"
        else "「$matchedName」(你说的是「$contact」，按读音匹配到的)"

        if (!send) {
            return "已打开与${who}的会话，正文「$text」已填好，等你按发送。"
        }

        // 5. 发送键。输入框非空时微信才把「+」换成「发送」,这个切换要时间。
        //    给 3 秒不够 —— 一轮跑通(14 秒)时正文填完 3 秒内就来找,按钮还没换出来,
        //    报"没找到发送按钮"。之前几次能找到,是因为中间隔着好几轮模型往返、
        //    界面早稳了,那是慢出来的运气,不是逻辑对。
        val sendBtn = waitForNode(8000) {
            (it.text?.toString() == "发送" || it.contentDescription?.toString() == "发送") &&
                    it.isVisibleToUser && it.isEnabled
        } ?: return "error: 等 8 秒仍没出现发送按钮(正文已填好，可手动发送)"
        if (!click(sendBtn)) return "error: 点发送失败(正文已填好，可手动发送)"
        toast("已发给「$matchedName」：$text")
        return "已发送给${who}:$text"
    }
}
