package io.mo.xiaoaiplug.config

import android.content.Context
import android.util.Log
import io.mo.xiaoaiplug.island.NativeIsland
import io.mo.xiaoaiplug.vision.VisionCapture
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.concurrent.Executors

/**
 * AI 客户端 + 工具执行循环。支持 OpenAI 兼容(含 xAI、硅基流动)和 Anthropic 两种报文。
 *
 * 内部一律用 OpenAI 的消息形状,Anthropic 的差异全压在 [postAnthropic] 里翻译 ——
 * 下面这套工具循环因此不用关心当前接的是谁。
 *
 * 两种工具调用方式都支持:
 *  - **原生 function calling**(首选):请求带 `tools` 数组,响应里读 `message.tool_calls`。
 *    结构化,不用猜方言。
 *  - **文本约定**(兜底):模型在正文里写 `<tool_call>{...}</tool_call>`。
 *    端点不认 `tools` 参数(400)时自动切到这条,并把工具表写进 system prompt。
 *
 * 同步阻塞,调用方须放到后台线程。
 */
object AiClient {

    private const val TAG = "XiaoAiProbe"
    // 轮数上限之外还有时间预算:语音场景真正的约束是用户等多久,不是轮数。
    // 预算耗尽或到了最后一轮,都改成「强制作答轮」:不许再调工具,只凭已有结果回答。
    // 每轮按 15 秒算（和安装包里 100 轮 / 1500 秒的口径一致），轮数可在配置页调。
    private const val TOOL_ROUND_BUDGET_MS = 15_000L

    /** 强制作答轮追加在最后一条工具结果后面的提示。 */
    private const val FORCE_ANSWER_NUDGE =
        "【系统】不能再调用工具了。请只根据上面已经拿到的结果，直接用口语回答用户；没查到或没做成的部分如实说明。"

    private const val ANTHROPIC_VERSION = "2023-06-01"
    // Anthropic 必填。语音助手的答案都很短,4096 够用还留了工具循环的余量。
    private const val ANTHROPIC_MAX_TOKENS = 4096
    // 点击工具执行块时展示的细节上限。日志里已有完整版本，界面只负责让人看清。
    private const val MAX_TOOL_DETAIL = 4000

    // 一轮里模型可能要求调好几个工具。串行跑的话 3 个工具 × 各自 shell 开销就是好几秒,
    // 而它们之间没有依赖关系 —— 并行跑,一轮的耗时就是最慢那个工具的耗时。
    private val toolPool = Executors.newCachedThreadPool { r ->
        Thread(r, "xiaoai-tool").apply { isDaemon = true }
    }

    // 任何 <tool_call>…</tool_call>,不管里面是 JSON 还是 XML。
    // 早先这里写死了 `\{.*?\}`(只认 JSON),结果模型改用 XML 方言时匹配不上 →
    // parseToolCalls 返回空 → 被当成"最终答案" → 整段 XML 标记被念了出来
    // (真机上就是那句"一堆英文":<tool_call><parameter name="command">get_device_info…)。
    // 现在统一由 ToolMarkup 捞出整块,再按内容判断方言。
    // XML 方言:<name>run_shell</name><arguments><command>id</command></arguments>
    private val XML_NAME = Regex("<name>\\s*(.*?)\\s*</name>", RegexOption.DOT_MATCHES_ALL)
    private val XML_ARGS_BLOCK = Regex("<arguments>(.*?)</arguments>", RegexOption.DOT_MATCHES_ALL)
    private val XML_TAG_PAIR = Regex("<(\\w+)>(.*?)</\\1>", RegexOption.DOT_MATCHES_ALL)

    // 另一种 XML 方言:<parameter name="command">id</parameter>
    private val XML_PARAM =
        Regex("<parameter\\s+name=\"(\\w+)\"\\s*>(.*?)</parameter>", RegexOption.DOT_MATCHES_ALL)

    /** 端点是否支持原生 tools。第一次被 400 拒绝后置为 false,本进程内不再重试。 */
    @Volatile
    private var nativeToolsSupported = true

    /** 一次工具调用:名字 + 参数 + 原生模式下的 id(回传时要对上)。 */
    private data class Call(val name: String, val args: JSONObject, val id: String?)

    /** 一次工具执行:结果 + 耗时。 */
    private data class ToolRun(val result: String, val durationMs: Long, val image: String? = null)

    /**
     * 「这轮没答上来」的软失败答案。
     *
     * 硬失败([chat] 抛异常)调用方本来就会当失败处理,但这一种是**正常返回**的字符串,
     * 光看返回值和真答案没有区别。调用方必须能认出它,否则会把失败当答案缓存/记历史 ——
     * 真机事故:天气问话遇到一次端点抖动返回本串,被 15 秒窗口缓存住;用户觉得不对再问
     * 一遍(同一句话 → 同一个 key),直接命中缓存原样重播,**连重试都没发生**,
     * 一次偶发抖动看起来就成了稳定故障。
     */
    const val FAILED_ANSWER = "(模型返回了无法解析的工具调用，没有得到答案)"

    /** 强制作答轮模型仍不肯作答时的软失败答案。和 [FAILED_ANSWER] 一样不能缓存、不能记历史。 */
    const val CAPPED_ANSWER = "(查询步骤太多，没能得出答案)"

    /** 用户在岛上点了停止。调用方按取消处理,不播报、不记历史。 */
    const val CANCELLED_ANSWER = "(任务已停止)"

    /** 调用方用它认软失败,别各自拿字符串比对。 */
    fun isSoftFailure(answer: String): Boolean =
        answer == FAILED_ANSWER || answer == CAPPED_ANSWER || answer == CANCELLED_ANSWER

    /**
     * 硬失败([chat] 抛异常)时念给用户、写进卡片的那句话。
     *
     * 早先这里一律用 [FAILED_ANSWER]:Key 填错、断网、额度用完,用户听到的都是
     * "模型返回了无法解析的工具调用" —— 只会去怀疑模型,完全找错了排查方向。
     * 这里只说原因和下一步,不带 HTTP 码这类技术细节(那些在记录页和测试连接里看)。
     */
    fun failureAnswer(t: Throwable): String {
        val f = classifyFailure(t)
        return "(请求失败：${f.reason}，${f.hint})"
    }

    /** 「测试连接」用:同一个原因,后面带上 HTTP 码和服务商的原话,方便对着排查。 */
    fun failureDetail(t: Throwable): String {
        val f = classifyFailure(t)
        return if (f.detail.isBlank()) f.reason else "${f.reason}（${f.detail}）"
    }

    /**
     * 拉服务商的模型列表(AI 接入页「获取列表」用),省得用户手打模型名打错。
     *
     * 两种协议都是 `GET {base}/models`:OpenAI 兼容带 Bearer,Anthropic 带 x-api-key +
     * anthropic-version。base 取 [AiConfig.effectiveEndpoint],用户填了完整的
     * `/chat/completions` 或 `/messages` 也认。失败照常抛,调用方用 [failureDetail] 说明。
     * 同步阻塞,放后台线程调。
     */
    fun listModels(config: AiConfig): List<String> {
        if (config.aiProvider == AiProvider.OFFICIAL) return emptyList()
        val base = config.effectiveEndpoint.trimEnd('/')
            .removeSuffix("/chat/completions")
            .removeSuffix("/messages")
        val headers = HashMap<String, String>()
        val wire = config.aiProvider.wire
        val url = when (wire) {
            AiProvider.Wire.OPENAI -> {
                if (config.apiKey.isNotBlank()) headers["Authorization"] = "Bearer ${config.apiKey}"
                URL("$base/models")
            }
            AiProvider.Wire.ANTHROPIC -> {
                headers["anthropic-version"] = ANTHROPIC_VERSION
                if (config.apiKey.isNotBlank()) headers["x-api-key"] = config.apiKey
                // 默认一页只有 20 个
                URL("$base/models?limit=1000")
            }
            AiProvider.Wire.NATIVE -> return emptyList()
        }
        HttpHeaders.merge(headers, config.customHeaders)
        val text = getText(url, headers).trim()
        // 标准形状是 {"data":[{"id":…}]};有的兼容端点用 "models",也有直接返回数组的
        val items = if (text.startsWith("[")) JSONArray(text) else JSONObject(text).let {
            it.optJSONArray("data") ?: it.optJSONArray("models") ?: JSONArray()
        }
        val ids = ArrayList<String>()
        for (i in 0 until items.length()) {
            val id = when (val item = items.opt(i)) {
                is JSONObject -> item.optString("id").ifBlank { item.optString("name") }
                is String -> item
                else -> ""
            }
            if (id.isNotBlank()) ids.add(id)
        }
        // Anthropic 本来就按发布时间新的在前;OpenAI 兼容端点的顺序没有意义,按名字排好找
        return if (wire == AiProvider.Wire.OPENAI) ids.distinct().sortedWith(String.CASE_INSENSITIVE_ORDER)
        else ids.distinct()
    }

    private fun getText(url: URL, headers: Map<String, String>): String {
        val conn = url.openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "GET"
            HttpHeaders.apply(conn, headers)
            // 只是拉个列表,用户在界面上等着,不用像对话那样给足 30/60 秒
            conn.connectTimeout = 15000
            conn.readTimeout = 20000
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader()?.use { it.readText() } ?: ""
            if (code !in 200..299) throw HttpError(code, text)
            return text
        } finally {
            conn.disconnect()
        }
    }

    private class Failure(val reason: String, val hint: String, val detail: String)

    private const val HINT_CONFIG = "请到模块里检查配置"
    private const val HINT_RETRY = "请稍后再试"

    /** 沿 cause 链找第一个认得的异常 —— 有的调用方会把网络异常再包一层。 */
    private fun classifyFailure(t: Throwable): Failure {
        var e: Throwable? = t
        while (e != null) {
            val name = e.javaClass.simpleName
            when (e) {
                is HttpError -> return httpFailure(e)
                is java.net.SocketTimeoutException -> return Failure("连接模型服务超时", HINT_RETRY, name)
                is java.net.UnknownHostException -> return Failure("找不到服务器", "请检查网络和接口地址", name)
                is java.net.ConnectException, is java.net.NoRouteToHostException ->
                    return Failure("连不上模型服务", "请检查网络和接口地址", name)
                is javax.net.ssl.SSLException -> return Failure("安全连接失败", HINT_CONFIG, name)
                is java.net.MalformedURLException -> return Failure("接口地址格式不对", HINT_CONFIG, name)
                is org.json.JSONException -> return Failure("服务商返回的内容无法解析", HINT_CONFIG, name)
                is java.io.IOException -> return Failure("网络请求失败", HINT_RETRY, name)
            }
            val next = e.cause
            e = if (next === e) null else next
        }
        return Failure("出现意外错误", HINT_RETRY, t.javaClass.simpleName)
    }

    private fun httpFailure(e: HttpError): Failure {
        val (reason, hint) = when (e.code) {
            400 -> "请求被服务商拒绝，可能是模型名不对" to HINT_CONFIG
            401 -> "API Key 无效或已过期" to HINT_CONFIG
            402 -> "账户余额不足" to HINT_CONFIG
            403 -> "API Key 没有权限使用这个模型" to HINT_CONFIG
            404 -> "接口地址或模型名不对" to HINT_CONFIG
            408, 504, 524 -> "服务商响应超时" to HINT_RETRY
            429 -> "请求太频繁或额度已用完" to HINT_RETRY
            in 500..599 -> "服务商暂时出错" to HINT_RETRY
            else -> "服务商返回错误" to HINT_RETRY
        }
        val said = serverMessage(e.body)
        return Failure(reason, hint, if (said.isBlank()) "HTTP ${e.code}" else "HTTP ${e.code}：$said")
    }

    /**
     * 从错误响应里捞服务商的原话。OpenAI 兼容是 `{"error":{"message":…}}`,
     * Anthropic 是 `{"type":"error","error":{"message":…}}`,也有直接 `{"message":…}` 的。
     * 不是 JSON(比如网关吐的 HTML 404 页)就不展示,一屏标签没有参考价值。
     */
    private fun serverMessage(body: String): String {
        val text = body.trim()
        if (!text.startsWith("{")) return ""
        val json = try { JSONObject(text) } catch (t: Throwable) { return "" }
        val msg = json.optJSONObject("error")?.optString("message").orEmpty()
            .ifBlank { json.optString("message") }
            .ifBlank { json.optString("error") }
        return msg.trim().take(160)
    }

    /**
     * 流式显示回调。传了它,每一轮模型调用就走 SSE 流式;不传(null)照旧整包读取。
     *
     * 只服务「显示」—— TTS 仍是拿到全文后整串播。工具循环一份代码通吃:流式重组出来的
     * assistant message 和非流式版本**形状完全一致**,循环逻辑不用改。
     *
     * 一条回复由多轮模型调用组成。按 harness 的分法,每轮只有三样东西:
     *  - 思考(reasoning):纯推理,只进思考区,绝不触发工具;
     *  - 正文(text):用户看到的内容,跨轮累积,不因工具调用被清空;
     *  - 工具调用:正文里的步骤。本轮正文定稿后通过 [onToolRound] 登记,
     *    执行完通过 [onToolResults] 回填状态,然后同一轮回复继续往下走。
     *
     * 一轮到底是「工具步」还是「最终答案」事先并不知道。策略是乐观推正文:
     *  - [onDelta]  流式期间反复回调,text 是本轮到目前为止的累计正文(单调增长)。
     *  - [onToolRound] 本轮确认要调工具:把本轮正文定稿进回复,并登记工具步骤。
     *  - [onToolResults] 工具执行完:回填步骤状态(成功/失败),正文继续。
     *  - [onComplete] 本轮确认是最终答案,text 是**清理过标记**的定稿(不受节流影响,保证末帧落地)。
     *  - [onDiscard] 本轮内容作废(空答案/无法解析的标记),撤回本轮尚未定稿的正文。
     */
    interface StreamSink {
        /** 从同一单调时钟采样。送播只表示交给播放器，不代表扬声器已经出声。 */
        val firstVisibleNs: Long? get() = null
        val firstSpeechChunkNs: Long? get() = null
        /** 本轮累计思考文本，与正文分开；不提供思考字段的模型不会触发。 */
        fun onThinking(text: String) {}
        fun onDelta(text: String)
        fun onComplete(text: String)
        fun onDiscard()

        /**
         * 本轮是工具步。[text] 是本轮正文定稿(已去掉工具标记,可能为空);
         * [calls] 是本轮要执行的工具,按模型给出的顺序。
         */
        fun onToolRound(text: String, calls: List<ToolCallInfo>) {}

        /** 工具执行结束,按 [onToolRound] 的顺序回填结果。 */
        fun onToolResults(results: List<ToolResultInfo>) {}
    }

    /** 正文里一个工具步骤的展示信息；label 是一句话，detail 是实际执行的命令/参数。 */
    data class ToolCallInfo(
        val name: String,
        val label: String,
        val detail: String = ""
    )

    /** 工具步骤的执行结果；output 是完整输出（有上限），detail 是失败时的一句话原因。 */
    data class ToolResultInfo(
        val name: String,
        val ok: Boolean,
        val detail: String = "",
        val output: String = "",
        val durationMs: Long = 0
    )

    /**
     * @param history 之前几轮的问答(由旧到新),拼在本轮提问前面当上下文。见 [ChatHistory]。
     * @param allowMutating 每次工具执行时求值:本轮是否确实由我们接管。
     *   false 时动作类工具(launch_app / set_setting / …)被拒绝执行。
     *   见 Tools.Spec.mutating 上的事故说明。
     * @param confirmShell 「询问」策略下的确认回调；命令需要用户当场允许时返回 true。
     */
    fun chat(
        config: AiConfig,
        userText: String,
        ctx: Context? = null,
        history: List<ChatTurn> = emptyList(),
        sink: StreamSink? = null,
        shouldStop: () -> Boolean = { false },
        nextSupplement: () -> String? = { null },
        confirmShell: (String) -> Boolean = { false },
        allowMutating: () -> Boolean = { true }
    ): String {
        // 包一层只为埋点:chatInternal 有三个 return 点,逐个改容易漏。
        // 失败原样往上抛,不改变调用方(HookEntry)看到的行为。
        val startedNs = System.nanoTime()
        fun elapsedMs(at: Long = System.nanoTime()) = (at - startedNs) / 1_000_000
        // 各阶段耗时。用户看到"这轮花了 7 秒"时,得能一眼分清是模型慢还是工具慢 ——
        // 早先只有一个总时长,只能拿 CHAT 和 TOOL 两条记录的时间戳倒推。
        val steps = ArrayList<Pair<String, Long>>()
        val thinking = ThinkingTrace()
        // 保持原来的流式/非流式选择，记录不受卡片「显示思考过程」开关影响。
        val recordingSink = sink?.let { downstream ->
            object : StreamSink by downstream {
                override fun onThinking(text: String) {
                    thinking.update(text)
                    downstream.onThinking(text)
                }
            }
        }
        return try {
            val answer = chatInternal(
                config, userText, ctx, history, recordingSink,
                shouldStop, nextSupplement, confirmShell, allowMutating, steps, thinking
            )
            LogClient.chat(
                ctx, userText, answer, config.effectiveModel,
                elapsedMs(), buildString {
                    append(formatSteps(steps))
                    sink?.firstVisibleNs?.let { append("\n首个正文：${elapsedMs(it)} ms") }
                    sink?.firstSpeechChunkNs?.let { append("\n首段送播：${elapsedMs(it)} ms") }
                }, thinking.text()
            )
            answer
        } catch (t: Throwable) {
            LogClient.error(
                ctx,
                "对话失败: ${failureDetail(t)}",
                "问: $userText\n\n${t.stackTraceToString()}",
                elapsedMs(),
                thinking = thinking.text()
            )
            throw t
        }
    }

    /** "模型 2.9s → 工具 0.8s → 模型 3.4s"。 */
    private fun formatSteps(steps: List<Pair<String, Long>>): String =
        steps.joinToString(" → ") { (name, ms) ->
            name + " " + String.format(Locale.US, "%.1f", ms / 1000.0) + "s"
        }

    private fun chatInternal(
        config: AiConfig,
        userText: String,
        ctx: Context?,
        history: List<ChatTurn>,
        sink: StreamSink?,
        shouldStop: () -> Boolean,
        nextSupplement: () -> String?,
        confirmShell: (String) -> Boolean,
        allowMutating: () -> Boolean,
        steps: MutableList<Pair<String, Long>>,
        thinking: ThinkingTrace
    ): String {
        if (shouldStop()) return CANCELLED_ANSWER
        var supplement = nextSupplement()
        val intent = if (supplement.isNullOrBlank() && (config.filterTools || config.localAnswers))
            SimpleQuery.match(userText) else null
        if (config.localAnswers && intent != null) {
            val started = System.currentTimeMillis()
            val answer = LocalAnswers.read(intent, config, ctx, allowMutating)
            if (answer != null) {
                if (shouldStop()) return CANCELLED_ANSWER
                supplement = nextSupplement()
                if (supplement.isNullOrBlank()) {
                    steps.add("本地查询" to System.currentTimeMillis() - started)
                    sink?.onComplete(answer)
                    return answer
                }
            }
        }
        val capture = if (config.visionEnabled) VisionCapture() else null
        val query = intent.takeIf { config.filterTools && supplement.isNullOrBlank() }
        val narrowed = if (query == SimpleQuery.CHAT) emptyList() else query?.let { intent ->
            Tools.enabled(config.enabledTools).filter { it.name == intent.tool }.ifEmpty { null }
        }
        var specs = narrowed ?: Tools.allSpecs(config.enabledTools, config.mcpServers)
        val useNative = config.useNativeTools && nativeToolsSupported
        // 模型说"我没有这个能力"时,必须能一眼分清是**没给它工具**还是**给了它没用** ——
        // 光看答案分不出来,只能靠猜。
        Log.i(TAG, "offering ${specs.size} tools (native=$useNative): " +
                specs.joinToString(",") { it.name })

        val messages = JSONArray()
        var requestConfig = config
        // 已有记忆无条件注入,**跟「记忆个性化录入」开关无关** —— 那个开关管的是模型能不能
        // 自己往里写(即 save_memory 工具的启停)。用户手填的记忆不该因为关了自动录入就失效。
        val memories = MemoryClient.list(ctx).let { if (config.fastMode) it.take(5) else it }
        fun systemContent() = buildList {
            add(config.effectiveSystemPrompt)
            if (!useNative && specs.isNotEmpty()) add(Tools.toPromptSpec(specs))
            if (memories.isNotEmpty()) add(
                "以下是你记住的关于用户的信息，回答时自然地用上，不要主动复述或提起「我记得」：\n" +
                    memories.joinToString("\n") { "- $it" }
            )
        }.joinToString("\n\n")
        val system = JSONObject().put("role", "system").put("content", systemContent())
        messages.put(system)
        // 用户可能中途改问另一件事，首句的工具筛选此后不再适用。
        var guard = ToolLoopGuard(userText)
        var decision = ToolLoopGuard.Decision.CONTINUE
        var filtered = narrowed != null
        fun restoreToolsForSupplement(text: String) {
            guard = ToolLoopGuard(text)
            decision = ToolLoopGuard.Decision.CONTINUE
            if (!filtered) return
            specs = Tools.allSpecs(config.enabledTools, config.mcpServers)
            filtered = false
            if (!useNative) system.put("content", systemContent())
        }
        // 历史一律走 user/assistant 交替的普通消息,**不能**用 role=system ——
        // postAnthropic 会把所有 system 消息折进顶层 system 字段(见那边的注释),
        // 上下文就变成系统提示词的一部分了。
        val context = if (config.fastMode) history.takeLast(2) else history
        for (turn in context) {
            messages.put(JSONObject().put("role", "user").put("content", turn.question))
            messages.put(JSONObject().put("role", "assistant").put("content", turn.answer))
        }
        if (context.isNotEmpty()) Log.i(TAG, "carrying ${context.size} turns of context")

        messages.put(JSONObject().put("role", "user").put("content", userText))

        val loopStart = System.currentTimeMillis()
        val maxRounds = config.maxToolRounds.coerceIn(MIN_TOOL_ROUNDS, MAX_TOOL_ROUNDS)
        val loopBudgetMs = maxRounds * TOOL_ROUND_BUDGET_MS
        // 上一轮有动作被 allowMutating 拦下:这轮动不了手,再给工具只会换着法子重试。
        var actionBlocked = false
        for (iter in 0 until maxRounds) {
            if (shouldStop()) {
                sink?.onDiscard()
                Log.i(TAG, "cancelled by island stop action")
                return CANCELLED_ANSWER
            }
            // 岛上的「补充」在下一轮开始前塞进最后一条消息，模型下一轮就能看到。
            // 不另起一条 user 消息：Anthropic 那边工具结果本身就是 user，连续两条会被部分代理拒绝。
            (supplement ?: nextSupplement())?.takeIf { it.isNotBlank() }?.let { text ->
                supplement = null
                restoreToolsForSupplement(text)
                val last = messages.optJSONObject(messages.length() - 1)
                if (last != null) {
                    when (val content = last.opt("content")) {
                        is JSONArray -> content.put(
                            JSONObject().put("type", "text").put("text", "【用户补充要求】$text")
                        )
                        else -> last.put(
                            "content",
                            last.optString("content") + "\n\n【用户补充要求】$text"
                        )
                    }
                } else {
                    messages.put(
                        JSONObject().put("role", "user").put("content", "【用户补充要求】$text")
                    )
                }
                Log.i(TAG, "supplement injected: $text")
            }
            thinking.nextRound()
            // 第 0 轮还没有任何工具结果,不存在"凭已有结果作答",所以收尾轮最早从第 1 轮起。
            val forceAnswer = iter > 0 && (
                actionBlocked || decision == ToolLoopGuard.Decision.FINISH ||
                    iter == maxRounds - 1 ||
                    System.currentTimeMillis() - loopStart > loopBudgetMs
                )
            if (forceAnswer) {
                Log.i(TAG, "forcing final answer at iter=$iter (blocked=$actionBlocked, " +
                        "elapsed=${System.currentTimeMillis() - loopStart}ms)")
            }
            val hint = if (forceAnswer) FORCE_ANSWER_NUDGE else decision.hint
            if (hint.isNotEmpty()) {
                // 提示并进最后一条(工具结果)里,不另起 user 消息 —— Anthropic 那边
                // 工具结果本身就是 user 消息,再追加一条就成了两条连续 user,有的代理端点不收。
                val last = messages.getJSONObject(messages.length() - 1)
                when (val content = last.opt("content")) {
                    // 截图轮的消息 content 是数组(text + image_url)，直接拼字符串会把图片吃掉
                    is JSONArray -> content.put(
                        JSONObject().put("type", "text").put("text", hint)
                    )
                    else -> last.put("content", last.optString("content") + "\n\n" + hint)
                }
            }

            val modelAt = System.currentTimeMillis()
            val offered = if (useNative) specs else emptyList()
            val reply = try {
                callModel(requestConfig, messages, offered, ctx, sink, forceAnswer)
            } catch (t: HttpError) {
                if (requestConfig.reasoning.isBlank() || !Reasoning.rejected(t.code, t.body)) throw t
                Log.w(TAG, "reasoning option rejected; retrying with provider defaults")
                requestConfig = requestConfig.copy(reasoning = "")
                callModel(requestConfig, messages, offered, ctx, sink, forceAnswer)
            }
            steps.add((if (forceAnswer) "模型(收尾)" else "模型") to System.currentTimeMillis() - modelAt)
            // 用户可能在模型请求期间点了停止；先收口，别再把这一轮的工具执行下去。
            if (shouldStop()) {
                sink?.onDiscard()
                Log.i(TAG, "cancelled by stop action after model call")
                return CANCELLED_ANSWER
            }
            val responseText = AiResponseText.fromMessage(reply)
            thinking.update(responseText.thinking)
            val content = responseText.answer
            if (responseText.thinking.isNotBlank()) sink?.onThinking(responseText.thinking)

            val calls = extractCalls(reply, content)
            if (forceAnswer && calls.isNotEmpty()) {
                // 端点不认 tool_choice=none 或模型无视提示,仍在调工具:不执行,有正文就用正文。
                Log.w(TAG, "model still calling tools on final round: ${calls.joinToString { it.name }}")
                val clean = stripToolTags(content)
                if (clean.isBlank()) {
                    sink?.onDiscard()
                    return CAPPED_ANSWER
                }
                sink?.onComplete(clean)
                return clean
            }
            if (calls.isEmpty()) {
                // 模型刚给出最终答案时，用户可能刚好发了引导。把这条答案作为 assistant 消息
                // 放回上下文，再补一条用户要求，让模型按引导修订，而不是把引导丢掉。
                val lateSteer = nextSupplement()?.takeIf { it.isNotBlank() }
                if (lateSteer != null && iter < maxRounds - 1) {
                    restoreToolsForSupplement(lateSteer)
                    Log.i(TAG, "late steer while finalizing, revising: $lateSteer")
                    NativeIsland.status("正在按引导调整…")
                    sink?.onDiscard()
                    messages.put(reply)
                    messages.put(
                        JSONObject().put("role", "user").put("content", "【用户补充要求】$lateSteer")
                    )
                    continue
                }
                // 没有工具调用 = 最终答案。但要防一种情况:内容里**确实有**工具标记,
                // 只是方言我们还不认识 —— 那 stripToolTags 之后会所剩无几,
                // 与其把残渣(或空串)当答案念出去,不如明说这轮没答上来。
                val clean = stripToolTags(content)
                if (clean.isBlank()) {
                    Log.w(TAG, "empty answer after stripping tool markup, raw=${content.take(200)}")
                    // 流式期间可能已经把残渣推上屏了,撤回占位。
                    sink?.onDiscard()
                    return FAILED_ANSWER
                }
                // 定稿落地:清理过标记的全文,不受节流影响,保证卡片停在完整答案上。
                sink?.onComplete(clean)
                return clean
            }

            // 这轮是工具步，不是「思考」：本轮的正文（例如「我先查一下」）属于这条回复，
            // 定稿进正文；工具调用作为正文里的步骤登记，执行状态也写回正文。
            // 思考区只保留 reasoning，不参与任何工具执行。
            sink?.onToolRound(stripToolTags(content), calls.map { toolCallInfo(it, specs) })

            // 原样回填 assistant 这一轮(原生模式要带上 tool_calls,否则模型对不上号)
            messages.put(reply)

            val toolAt = System.currentTimeMillis()
            val runs = runCallsParallel(
                calls, ctx, iter, allowMutating, config.effectiveShellPolicy,
                specs, confirmShell, shouldStop, capture
            )
            if (shouldStop()) return CANCELLED_ANSWER
            steps.add(
                (if (calls.size == 1) "工具" else "工具×${calls.size}")
                        to System.currentTimeMillis() - toolAt
            )
            decision = guard.observe(calls.mapIndexed { index, call ->
                ToolLoopGuard.Observation(call.name, call.args, runs[index].result)
            })
            if (decision != ToolLoopGuard.Decision.CONTINUE) {
                Log.i(TAG, "tool loop guard iter=$iter decision=$decision")
            }
            val results = runs.map { it.result }
            sink?.onToolResults(calls.zip(runs).map { (call, run) -> toolResultInfo(call, run) })
            if (results.any { it.startsWith(Tools.MUTATING_BLOCKED) }) actionBlocked = true
            // 超级岛:第 3 轮工具之后才开始显示百分比,前两轮保持"正在理解你的问题…"
            NativeIsland.progress(iter + 1, maxRounds)

            val images = runs.mapNotNull { it.image }
            if (calls.any { it.id != null }) {
                // 原生协议:每个调用一条 role=tool 消息
                for ((call, run) in calls.zip(runs)) {
                    val result = toolContent(config.aiProvider.wire, run.result, run.image)
                    messages.put(
                        JSONObject()
                            .put("role", "tool")
                            .put("tool_call_id", call.id ?: call.name)
                            .put("name", call.name)
                            .put("content", result)
                    )
                }
                // OpenAI 的 tool 消息只支持文本：截图另起一条 user 消息。
                // Anthropic 的图片会在 anthropicRequest 里塞进对应的 tool_result，不用这条。
                if (images.isNotEmpty() && config.aiProvider.wire == AiProvider.Wire.OPENAI) {
                    val content = JSONArray()
                    content.put(
                        JSONObject().put("type", "text")
                            .put("text", "（以下是本轮工具返回的截图，供你查看。）")
                    )
                    for (b64 in images) content.put(openAiImageBlock(b64))
                    if (content.length() > 1) {
                        messages.put(JSONObject().put("role", "user").put("content", content))
                    }
                }
            } else {
                // 文本约定:拼成一条 user 消息回传;有截图就用 content 数组同时带上文字和图片
                val sb = StringBuilder()
                for ((call, result) in calls.zip(results)) {
                    sb.append("<tool_response>\n")
                        .append(JSONObject().put("name", call.name).put("content", result))
                        .append("\n</tool_response>\n")
                }
                val content: Any = if (images.isEmpty()) {
                    sb.toString()
                } else {
                    JSONArray().put(JSONObject().put("type", "text").put("text", sb.toString())).apply {
                        for (b64 in images) put(openAiImageBlock(b64))
                    }
                }
                messages.put(JSONObject().put("role", "user").put("content", content))
            }
        }
        // 走不到这里:最后一轮必是强制作答轮,不管模型怎么答都会在循环里 return。
        sink?.onDiscard()
        return CAPPED_ANSWER
    }

    /** 并行执行本轮所有工具,返回与 calls 同序的结果和耗时。 */
    private fun runCallsParallel(
        calls: List<Call>, ctx: Context?, iter: Int, allowMutating: () -> Boolean,
        shellPolicy: Tools.ShellPolicy,
        specs: List<Tools.Spec>,
        confirmShell: (String) -> Boolean,
        shouldStop: () -> Boolean,
        capture: VisionCapture?
    ): List<ToolRun> {
        val start = System.currentTimeMillis()
        return runToolBatch(toolPool, calls, shouldStop, onFailure = { call, error ->
            val msg = "error: 工具 ${call.name} 执行失败: $error"
            LogClient.error(ctx, "工具超时/失败: ${call.name}", msg)
            ToolRun(msg, System.currentTimeMillis() - start)
        }) { call, stopped ->
            var image: String? = null
            val result = Tools.execute(
                call.name, call.args, ctx, allowMutating, stopped, capture, { image = it },
                shellPolicy, specs, confirmShell
            )
            val took = System.currentTimeMillis() - start
            logCall(iter, call, took, result, ctx)
            ToolRun(result, took, image)
        }
    }

    // 这个循环最多能烧 6 轮 × (模型往返 + 工具耗时),真机上见过整整 30 秒
    // 最后还是"未得到最终答案"。不打日志的话它就是个黑盒,只能干瞪眼。
    private fun logCall(iter: Int, c: Call, tookMs: Long, result: String, ctx: Context?) {
        Log.i(TAG, "tool iter=$iter name=${c.name} args=${c.args} " +
                "took=${tookMs}ms result=${result.take(120)}")
        // 落盘一份,好让手机不在电脑边上时也能事后翻。写入是 fire-and-forget 的。
        LogClient.tool(ctx, c.name, c.args.toString(), result, tookMs)
    }

    /**
     * 先看原生 tool_calls,没有再回退去正文里捞文本约定。
     *
     * [content] 只来自 assistant 的正文(见 [AiResponseText.answer])—— thinking /
     * reasoning_content 永远不参与工具提取,所以思考里写了什么都不会被执行。
     */
    private fun extractCalls(reply: JSONObject, content: String): List<Call> {
        val native = reply.optJSONArray("tool_calls")
        if (native != null && native.length() > 0) {
            val out = ArrayList<Call>()
            for (i in 0 until native.length()) {
                val tc = native.optJSONObject(i) ?: continue
                val fn = tc.optJSONObject("function") ?: continue
                val name = fn.optString("name", "")
                if (name.isBlank()) continue
                // arguments 按规范是**字符串化**的 JSON,但有的端点直接给对象
                val args = when (val a = fn.opt("arguments")) {
                    is JSONObject -> a
                    is String -> try { JSONObject(a) } catch (t: Throwable) { JSONObject() }
                    else -> JSONObject()
                }
                out.add(Call(name, args, tc.optString("id", "call_$i")))
            }
            if (out.isNotEmpty()) return out
        }
        return parseToolCalls(content)
    }

    /** 给正文显示用的工具步骤：一句短标题 + 实际执行的命令/参数。 */
    private fun toolCallInfo(call: Call, specs: List<Tools.Spec>): ToolCallInfo {
        val raw = specs.firstOrNull { it.name == call.name }?.description?.trim().orEmpty()
        val concise = when {
            raw.isBlank() -> call.name
            call.name.startsWith("mcp_") -> raw
            else -> raw
                .substringBefore('：')
                .substringBefore('，')
                .substringBefore(',')
                .substringBefore('（')
                .substringBefore('(')
                .trim()
                .trimEnd('。', '，', ',', '.')
                .ifBlank { raw }
        }
        return ToolCallInfo(
            name = call.name,
            label = if (concise.length > 24) concise.take(23) + "…" else concise,
            detail = callDetail(call)
        )
    }

    /**
     * 点击工具块后展示的「执行的代码」。run_shell 直接给命令；
     * 其它工具给格式化后的参数 JSON，方便核对它到底传了什么。
     */
    private fun callDetail(call: Call): String {
        if (call.name == Tools.RUN_SHELL) {
            val command = call.args.optString("command")
                .ifBlank { call.args.optString("cmd") }
                .trim()
            if (command.isNotEmpty()) return command.take(MAX_TOOL_DETAIL)
        }
        if (call.args.length() == 0) return ""
        val text = try {
            call.args.toString(2)
        } catch (_: Throwable) {
            call.args.toString()
        }
        return text.take(MAX_TOOL_DETAIL)
    }

    /** 工具步骤结果：完整输出（截断上限）+ 耗时 + 失败时的一句话原因。 */
    private fun toolResultInfo(call: Call, run: ToolRun): ToolResultInfo {
        val trimmed = run.result.trim()
        val failed = trimmed.startsWith("error:", ignoreCase = true)
        val detail = if (failed) {
            trimmed.substring(6).trim().lineSequence().firstOrNull().orEmpty().take(80)
        } else ""
        val output = if (run.result.length > MAX_TOOL_DETAIL) {
            run.result.take(MAX_TOOL_DETAIL) + "\n…（输出过长，已截断）"
        } else {
            run.result
        }
        return ToolResultInfo(
            name = call.name,
            ok = !failed,
            detail = detail,
            output = output,
            durationMs = run.durationMs
        )
    }

    /**
     * 发一次请求,返回 assistant 那条 message(含可能的 tool_calls)。
     * 带 tools 时若端点回 400,认为它不支持原生 function calling,降级重来一次。
     */
    private fun callModel(
        config: AiConfig,
        messages: JSONArray,
        specs: List<Tools.Spec>,
        ctx: Context?,
        sink: StreamSink?,
        forceAnswer: Boolean = false
    ): JSONObject {
        if (forceAnswer && specs.isNotEmpty()) {
            // 收尾轮仍要带 tools:Anthropic 历史里有 tool_use 块时请求必须定义 tools。
            // 用 tool_choice=none 禁止再调。有的兼容端点不认 none 会回 400 ——
            // 那不代表它不支持原生工具(前几轮刚用过),所以不走下面的降级,退回 auto 只靠提示收尾。
            try {
                return request(config, messages, specs, sink, noToolCalls = true)
            } catch (t: HttpError) {
                if (t.code != 400 || Reasoning.rejected(t.code, t.body)) throw t
                Log.w(TAG, "endpoint rejected tool_choice=none, retrying with auto: ${t.body.take(200)}")
            }
        }
        return try {
            request(config, messages, specs, sink)
        } catch (t: HttpError) {
            if (specs.isNotEmpty() && t.code == 400 && !Reasoning.rejected(t.code, t.body)) {
                Log.w(TAG, "endpoint rejected native tools (400), falling back to text convention: ${t.body.take(200)}")
                LogClient.error(
                    ctx,
                    "端点不支持原生 function calling，已降级",
                    "HTTP 400。之后本进程都改走文本约定。\n\n${t.body.take(2000)}"
                )
                nativeToolsSupported = false
                // 这一轮先按无工具重发;下一轮 chat() 会走文本约定并把工具表写进 prompt。
                // 注意本轮模型看不到工具表,可能直接给个"我不知道"——可以接受,
                // 因为降级只会发生一次,之后整个进程都走文本路。
                // 400 在流开始前就从 responseCode 拿到,此刻 sink 还没推过任何 delta,重发照常带 sink。
                request(config, messages, emptyList(), sink)
            } else throw t
        }
    }

    /**
     * 按服务商选报文格式。
     *
     * 不管走哪条路,**进出这个函数的都是 OpenAI 形状**:入参 `messages` 是 OpenAI 的
     * 消息数组,返回值是 OpenAI 的 assistant message。Anthropic 那条路在函数内部
     * 完成来回翻译,这样上面的工具循环一份代码通吃两种协议。
     */
    private fun request(
        config: AiConfig,
        messages: JSONArray,
        specs: List<Tools.Spec>,
        sink: StreamSink?,
        noToolCalls: Boolean = false
    ): JSONObject = when (config.aiProvider.wire) {
        AiProvider.Wire.OPENAI ->
            if (sink != null) postOpenAiStream(config, messages, specs, sink, noToolCalls)
            else postOpenAi(config, messages, specs, noToolCalls)
        AiProvider.Wire.ANTHROPIC ->
            if (sink != null) postAnthropicStream(config, messages, specs, sink, noToolCalls)
            else postAnthropic(config, messages, specs, noToolCalls)
        AiProvider.Wire.NATIVE ->
            throw IllegalStateException("官方模型由小爱原生回答，不走 AiClient")
    }

    private class HttpError(val code: Int, val body: String) : RuntimeException("HTTP $code: $body")

    /** OpenAI /chat/completions 的 url + headers + body(不含 stream)。流式与非流式共用。 */
    private fun openAiRequest(
        config: AiConfig,
        messages: JSONArray,
        specs: List<Tools.Spec>,
        noToolCalls: Boolean
    ): Triple<URL, Map<String, String>, JSONObject> {
        val body = JSONObject()
            .put("model", config.effectiveModel)
            .put("messages", messages)
        Reasoning.applyTo(body, config.aiProvider, config.reasoning)
        if (specs.isNotEmpty()) {
            body.put("tools", Tools.toOpenAiSchema(specs))
            body.put("tool_choice", if (noToolCalls) "none" else "auto")
        }
        val base = config.effectiveEndpoint.trimEnd('/')
        val url = URL(if (base.endsWith("/chat/completions")) base else "$base/chat/completions")
        val headers = HashMap<String, String>()
        if (config.apiKey.isNotBlank()) headers["Authorization"] = "Bearer ${config.apiKey}"
        HttpHeaders.merge(headers, config.customHeaders)
        return Triple(url, headers, body)
    }

    private fun postOpenAi(
        config: AiConfig,
        messages: JSONArray,
        specs: List<Tools.Spec>,
        noToolCalls: Boolean
    ): JSONObject {
        val (url, headers, body) = openAiRequest(config, messages, specs, noToolCalls)
        return postJson(url, headers, body)
            .getJSONArray("choices")
            .getJSONObject(0)
            .getJSONObject("message")
    }

    /**
     * OpenAI 流式。`stream=true` 后响应是一串 `data: {choices[0].delta}`,以 `[DONE]` 收尾。
     * 一边收一边把正文 delta 推给 sink,tool_calls 的碎片按 index 拼起来,
     * 最终重组成和 [postOpenAi] **完全一样**的 assistant message(content + 可能的 tool_calls)。
     */
    private fun postOpenAiStream(
        config: AiConfig,
        messages: JSONArray,
        specs: List<Tools.Spec>,
        sink: StreamSink,
        noToolCalls: Boolean
    ): JSONObject {
        val (url, headers, body) = openAiRequest(config, messages, specs, noToolCalls)
        body.put("stream", true)

        val response = OpenAiResponseStream { text ->
            if (text.thinking.isNotBlank()) sink.onThinking(text.thinking)
            if (text.answer.isNotBlank()) sink.onDelta(text.answer)
        }
        postJsonStream(url, headers, body) { payload ->
            val obj = try { JSONObject(payload) } catch (_: Exception) { return@postJsonStream }
            logCacheUsage(obj)
            obj.optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("delta")?.let(response::accept)
        }
        return response.toMessage()
    }

    /**
     * Anthropic Messages API。和 OpenAI 有三处对不上,都在这儿抹平:
     *  1. system 不在 messages 里,是顶层字段
     *  2. 工具结果不是 role=tool,是塞进 user 消息的 tool_result 块 ——
     *     而且同一轮的多个结果必须**并在同一条** user 消息里,分开发会被判为漏答
     *  3. max_tokens 必填
     *
     * 不主动开启 thinking；如果端点返回思考块，显示并在工具循环中保留签名。
     */
    private fun postAnthropic(
        config: AiConfig,
        messages: JSONArray,
        specs: List<Tools.Spec>,
        noToolCalls: Boolean
    ): JSONObject {
        val (url, headers, body) = anthropicRequest(config, messages, specs, noToolCalls)
        return anthropicToOpenAi(postJson(url, headers, body))
    }

    /** Anthropic /messages 的 url + headers + body(不含 stream)。流式与非流式共用。 */
    private fun anthropicRequest(
        config: AiConfig,
        messages: JSONArray,
        specs: List<Tools.Spec>,
        noToolCalls: Boolean
    ): Triple<URL, Map<String, String>, JSONObject> {
        val system = StringBuilder()
        val converted = JSONArray()
        for (i in 0 until messages.length()) {
            val m = messages.optJSONObject(i) ?: continue
            when (m.optString("role")) {
                "system" -> {
                    if (system.isNotEmpty()) system.append("\n\n")
                    system.append(m.optString("content"))
                }
                "tool" -> {
                    val content = m.get("content")
                    val block = JSONObject()
                        .put("type", "tool_result")
                        .put("tool_use_id", m.optString("tool_call_id", m.optString("name")))
                        .put("content", content)
                    // 紧邻的上一条已经是"装工具结果的 user 消息"就并进去,否则新开一条
                    val last = converted.optJSONObject(converted.length() - 1)
                    if (last != null && last.optString("role") == "user" && last.opt("content") is JSONArray) {
                        last.getJSONArray("content").put(block)
                    } else {
                        converted.put(
                            JSONObject().put("role", "user").put("content", JSONArray().put(block))
                        )
                    }
                }
                "assistant" -> converted.put(assistantToAnthropic(m))
                else -> {
                    val raw = m.opt("content")
                    val content: Any = if (raw is JSONArray) {
                        val blocks = JSONArray()
                        for (j in 0 until raw.length()) {
                            val b = raw.optJSONObject(j) ?: continue
                            when (b.optString("type")) {
                                "text" -> blocks.put(
                                    JSONObject().put("type", "text").put("text", b.optString("text"))
                                )
                                "image_url" -> {
                                    val url = b.optJSONObject("image_url")?.optString("url").orEmpty()
                                    val data = url.substringAfter("base64,", "")
                                    if (data.isNotEmpty()) blocks.put(anthropicImageBlock(data))
                                }
                            }
                        }
                        blocks
                    } else {
                        m.optString("content")
                    }
                    converted.put(JSONObject().put("role", "user").put("content", content))
                }
            }
        }

        val body = JSONObject()
            .put("model", config.effectiveModel)
            .put("max_tokens", ANTHROPIC_MAX_TOKENS)
            .put("messages", converted)
        Reasoning.applyTo(body, config.aiProvider, config.reasoning)
        if (system.isNotEmpty()) body.put("system", system.toString())
        if (specs.isNotEmpty()) {
            body.put("tools", Tools.toAnthropicSchema(specs))
            body.put("tool_choice", JSONObject().put("type", if (noToolCalls) "none" else "auto"))
        }

        val base = config.effectiveEndpoint.trimEnd('/')
        val url = URL(if (base.endsWith("/messages")) base else "$base/messages")
        val headers = HashMap<String, String>()
        headers["anthropic-version"] = ANTHROPIC_VERSION
        if (config.apiKey.isNotBlank()) headers["x-api-key"] = config.apiKey
        HttpHeaders.merge(headers, config.customHeaders)
        return Triple(url, headers, body)
    }

    /**
     * Anthropic 流式。事件流里 `content_block_start/delta/stop`、`message_delta` 各带 `type`,
     * 逐条读:`text_delta` 累积正文并推给 sink,`input_json_delta` 把 tool_use 的入参碎片拼起来。
     * 最终重组成和 [postAnthropic] 一样、经 [anthropicToOpenAi] 之后的 OpenAI 形状 assistant message。
     */
    private fun postAnthropicStream(
        config: AiConfig,
        messages: JSONArray,
        specs: List<Tools.Spec>,
        sink: StreamSink,
        noToolCalls: Boolean
    ): JSONObject {
        val (url, headers, body) = anthropicRequest(config, messages, specs, noToolCalls)
        body.put("stream", true)

        val response = AnthropicResponseStream { text ->
            if (text.thinking.isNotBlank()) sink.onThinking(text.thinking)
            if (text.answer.isNotBlank()) sink.onDelta(text.answer)
        }
        postJsonStream(url, headers, body) { payload ->
            val obj = try { JSONObject(payload) } catch (_: Exception) { return@postJsonStream }
            logCacheUsage(obj)
            response.accept(obj)
        }
        return response.toMessage()
    }

    /** OpenAI 的 assistant message → Anthropic 的 assistant 消息(tool_calls 变 tool_use 块)。 */
    private fun assistantToAnthropic(m: JSONObject): JSONObject {
        m.optJSONArray("anthropic_content")?.let {
            return JSONObject().put("role", "assistant").put("content", it)
        }
        val calls = m.optJSONArray("tool_calls")
        val text = m.optString("content", "")
        if (calls == null || calls.length() == 0) {
            return JSONObject().put("role", "assistant").put("content", text)
        }
        val blocks = JSONArray()
        if (text.isNotBlank()) blocks.put(JSONObject().put("type", "text").put("text", text))
        for (i in 0 until calls.length()) {
            val c = calls.optJSONObject(i) ?: continue
            val fn = c.optJSONObject("function") ?: continue
            // arguments 按 OpenAI 规范是字符串化的 JSON,Anthropic 的 input 要的是对象
            val args = when (val a = fn.opt("arguments")) {
                is JSONObject -> a
                is String -> try { JSONObject(a) } catch (t: Throwable) { JSONObject() }
                else -> JSONObject()
            }
            blocks.put(
                JSONObject()
                    .put("type", "tool_use")
                    .put("id", c.optString("id", "call_$i"))
                    .put("name", fn.optString("name"))
                    .put("input", args)
            )
        }
        return JSONObject().put("role", "assistant").put("content", blocks)
    }

    /** 只使用本次工具返回的附件，普通文本永远不解析为图片引用。 */
    internal fun toolContent(wire: AiProvider.Wire, text: String, image: String?): Any =
        if (wire == AiProvider.Wire.ANTHROPIC && image != null) {
            JSONArray().put(JSONObject().put("type", "text").put("text", text))
                .put(anthropicImageBlock(image))
        } else text

    private fun openAiImageBlock(base64: String): JSONObject =
        JSONObject()
            .put("type", "image_url")
            .put("image_url", JSONObject().put("url", "data:image/jpeg;base64,$base64"))

    private fun anthropicImageBlock(base64: String): JSONObject =
        JSONObject()
            .put("type", "image")
            .put(
                "source",
                JSONObject()
                    .put("type", "base64")
                    .put("media_type", "image/jpeg")
                    .put("data", base64)
            )

    /** Anthropic 响应 → OpenAI 形状的 assistant message,好让上面的循环原样处理。 */
    private fun anthropicToOpenAi(resp: JSONObject): JSONObject = AiResponseText.fromAnthropic(resp)

    private fun logCacheUsage(response: JSONObject) {
        cachedInputTokens(response)?.let { Log.i(TAG, "prompt cache: $it input tokens reused") }
    }

    /**
     * 一次 POST。
     *
     * **不要在正常路径上 disconnect()** —— 它会关掉底层 socket 并把它踢出 keep-alive 池,
     * 而一轮对话至少两次请求(决定调工具 + 组织答案),打向同一个 host。
     * 实测这个端点新建连接要 133ms 握手(TTFB 186ms),复用连接 TTFB 只要 56ms。
     * 把响应体**读完**(下面两个 `use` 都读到 EOF,包括 4xx 的 errorStream)就够了,
     * HttpURLConnection 自己会把连接还回池子。
     *
     * 出异常时才 disconnect:那种连接状态不明(可能还剩没读完的字节),
     * 留在池子里会毒害下一次请求。
     */
    private fun postJson(url: URL, headers: Map<String, String>, body: JSONObject): JSONObject {
        val conn = url.openConnection() as HttpURLConnection
        var bodyDrained = false
        try {
            conn.requestMethod = "POST"
            conn.setRequestProperty("Content-Type", "application/json")
            HttpHeaders.apply(conn, headers)
            conn.doOutput = true
            conn.connectTimeout = 30000
            conn.readTimeout = 60000

            conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }

            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader()?.use { it.readText() } ?: ""
            // HttpError 也是读完整个 body 之后才抛的,连接同样是干净的、可复用
            bodyDrained = true
            if (code !in 200..299) throw HttpError(code, text)
            return JSONObject(text).also(::logCacheUsage)
        } finally {
            if (!bodyDrained) conn.disconnect()
        }
    }

    /**
     * 一次流式 POST。请求体须自带 `"stream": true`。
     *
     * 逐行读 SSE,把每条 `data:` 载荷(去掉前缀、跳过 `[DONE]` 与 `event:`/心跳行)交给 [onData]。
     * 复用与 [postJson] 同理:**读到 EOF**(哪怕看到 `[DONE]` 也继续读干净)连接才算干净、可还池;
     * 中途异常/没读完就 disconnect,免得半条流毒害下一次请求。
     *
     * 非 2xx 时和 [postJson] 一样:读完 errorStream 抛 [HttpError],让上层 400 降级逻辑照常触发 ——
     * 状态码在流开始前就拿到,此刻一个 delta 都还没推,sink 状态干净。
     */
    private fun postJsonStream(
        url: URL,
        headers: Map<String, String>,
        body: JSONObject,
        onData: (String) -> Unit
    ) {
        val conn = url.openConnection() as HttpURLConnection
        var drained = false
        try {
            conn.requestMethod = "POST"
            conn.setRequestProperty("Content-Type", "application/json")
            conn.setRequestProperty("Accept", "text/event-stream")
            HttpHeaders.apply(conn, headers)
            conn.doOutput = true
            conn.connectTimeout = 30000
            // 流式下 readTimeout 是「两次数据之间」的间隔,不是总时长 —— 60s 没有 token 才算超时,足够。
            conn.readTimeout = 60000

            conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }

            val code = conn.responseCode
            if (code !in 200..299) {
                val text = conn.errorStream?.bufferedReader()?.use { it.readText() } ?: ""
                drained = true
                throw HttpError(code, text)
            }
            conn.inputStream.bufferedReader().use { reader ->
                var done = false
                while (true) {
                    val line = reader.readLine() ?: break   // EOF
                    if (done) continue                        // [DONE] 之后只管把流读干净
                    if (line.isEmpty() || !line.startsWith("data:")) continue
                    val payload = line.substring(5).trim()
                    if (payload == "[DONE]") { done = true; continue }
                    if (payload.isNotEmpty()) onData(payload)
                }
            }
            drained = true
        } finally {
            if (!drained) conn.disconnect()
        }
    }

    // 解析所有 <tool_call>,返回调用列表。JSON 和 XML 两种方言都认。
    private fun parseToolCalls(content: String): List<Call> {
        val out = ArrayList<Call>()
        for (body in ToolMarkup.blocks(content)) {
            val parsed = if (body.startsWith("{")) parseJsonCall(body) else parseXmlCall(body)
            if (parsed != null) out.add(parsed)
        }
        return out
    }

    private fun parseJsonCall(body: String): Call? {
        return try {
            val obj = JSONObject(body)
            val name = obj.optString("name", "")
            if (name.isBlank()) return null
            // arguments 可能是对象,也可能是被转义的字符串
            val args = when (val a = obj.opt("arguments")) {
                is JSONObject -> a
                is String -> try { JSONObject(a) } catch (t: Throwable) { JSONObject() }
                else -> JSONObject()
            }
            Call(name, args, null)
        } catch (t: Throwable) {
            null
        }
    }

    // XML 方言有两种写法,都见过:
    //   <name>run_shell</name><arguments><command>id</command></arguments>
    //   <parameter name="command">id</parameter>          (没有 <name>,工具名靠猜)
    private fun parseXmlCall(body: String): Call? {
        val args = JSONObject()
        var name = XML_NAME.find(body)?.groupValues?.get(1)?.trim().orEmpty()

        val argsBlock = XML_ARGS_BLOCK.find(body)?.groupValues?.get(1)
        if (argsBlock != null) {
            for (m in XML_TAG_PAIR.findAll(argsBlock)) {
                args.put(m.groupValues[1], m.groupValues[2].trim())
            }
        }
        for (m in XML_PARAM.findAll(body)) {
            args.put(m.groupValues[1], m.groupValues[2].trim())
        }
        // 没给工具名但给了 command,按 shell 处理 —— 这是实测最常见的残缺形态
        if (name.isBlank() && args.has("command")) name = "run_shell"
        if (name.isBlank()) return null
        return Call(name, args, null)
    }

    // 去掉最终答案里残留的工具标记。这是最后一道闸:不管模型用哪种方言、
    // 也不管解析有没有成功,这些标记都绝不能流到卡片和 TTS 上。
    // (真机事故:XML 方言没被识别,整段 <tool_call><parameter name=…> 被当答案念了出来。)
    private fun stripToolTags(content: String): String = ToolMarkup.strip(content)
}
