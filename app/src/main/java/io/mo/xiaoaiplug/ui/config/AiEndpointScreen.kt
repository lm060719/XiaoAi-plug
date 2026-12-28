package io.mo.xiaoaiplug.ui.config

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.mo.xiaoaiplug.config.AiProvider
import io.mo.xiaoaiplug.config.Reasoning
import io.mo.xiaoaiplug.config.DEFAULT_SYSTEM_PROMPT
import io.mo.xiaoaiplug.config.MAX_CONTEXT_TURNS
import io.mo.xiaoaiplug.config.MAX_TOOL_ROUNDS
import io.mo.xiaoaiplug.config.MIN_CONTEXT_TURNS
import io.mo.xiaoaiplug.config.MIN_TOOL_ROUNDS
import io.mo.xiaoaiplug.ui.ConfigViewModel
import io.mo.xiaoaiplug.ui.ModelListState
import io.mo.xiaoaiplug.ui.TestState
import io.mo.xiaoaiplug.ui.nav.CardContentPadding
import io.mo.xiaoaiplug.ui.nav.CardHorizontalPadding
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.extended.Hide
import top.yukonga.miuix.kmp.icon.extended.Show
import top.yukonga.miuix.kmp.preference.SwitchPreference
import top.yukonga.miuix.kmp.preference.WindowDropdownPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme
import java.util.Locale

@Composable
fun AiEndpointScreen(vm: ConfigViewModel, bottomInset: Dp, onBack: () -> Unit) {
    val config by vm.config.collectAsStateWithLifecycle()
    val testState by vm.testState.collectAsStateWithLifecycle()
    val modelList by vm.modelList.collectAsStateWithLifecycle()
    var keyVisible by remember { mutableStateOf(false) }
    val focusManager = LocalFocusManager.current

    val provider = config.aiProvider
    val providers = AiProvider.entries

    // 离开这一页时收掉模型列表,免得下次进来弹窗自己冒出来
    DisposableEffect(Unit) { onDispose { vm.dismissModelList() } }

    SubScreen(title = "AI 接入", bottomInset = bottomInset, onBack = onBack) {
        item { SmallTitle("服务商") }
        item {
            Card(Modifier.fillMaxWidth()) {
                WindowDropdownPreference(
                    title = "接入方式",
                    items = providers.map { it.label },
                    selectedIndex = providers.indexOf(provider),
                    // 只存 key，不动用户已填的地址/模型 —— 那两个留空就自动跟着新服务商的默认走，
                    // 填过的则原样保留，切回来还在。
                    onSelectedIndexChange = { i ->
                        vm.update { it.copy(provider = providers[i].key, reasoning = "") }
                    }
                )
            }
        }
        if (provider == AiProvider.OFFICIAL) {
            item { SmallTitle("官方模型") }
            item {
                Card(Modifier.fillMaxWidth(), insideMargin = CardContentPadding) {
                    Text(
                        text = "由小爱原生模型回答，模块不接管这一轮：端点、密钥、提示词、工具都不参与，" +
                            "回答、播报和界面的行为与小爱一致。",
                        fontSize = MiuixTheme.textStyles.footnote1.fontSize,
                        modifier = Modifier.padding(vertical = 6.dp)
                    )
                    Text(
                        text = "拦截规则、屏幕控制开关、灵动岛等模块功能仍然生效。切回其他服务商即恢复自定义 AI。",
                        fontSize = MiuixTheme.textStyles.footnote2.fontSize,
                        color = MiuixTheme.colorScheme.onBackgroundVariant,
                        modifier = Modifier.padding(bottom = 8.dp)
                    )
                }
            }
        } else {
        // 自定义服务商：完整的端点/提示词/工具设置
        item { SmallTitle("端点") }
        item {
            Card(Modifier.fillMaxWidth(), insideMargin = CardContentPadding) {
                ConfigTextField(
                    value = config.endpoint,
                    onValueChange = { v -> vm.updateText { it.copy(endpoint = v) } },
                    // 留空时这行灰字就是实际会用的地址，不是单纯的提示
                    label = provider.defaultEndpoint,
                    useLabelAsPlaceholder = true,
                    modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp)
                )
                ConfigTextField(
                    value = config.apiKey,
                    onValueChange = { v -> vm.updateText { it.copy(apiKey = v) } },
                    label = "API Key",
                    useLabelAsPlaceholder = false,
                    // 密钥默认打码：这一页随时可能被人瞄到，也可能被截图发出去问问题
                    visualTransformation = if (keyVisible) VisualTransformation.None
                    else PasswordVisualTransformation(),
                    trailingIcon = {
                        IconButton(onClick = { keyVisible = !keyVisible }) {
                            Icon(
                                imageVector = if (keyVisible) MiuixIcons.Hide else MiuixIcons.Show,
                                contentDescription = if (keyVisible) "隐藏" else "显示",
                                tint = MiuixTheme.colorScheme.onSurfaceVariantActions
                            )
                        }
                    },
                    modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp)
                )

                ConfigTextField(
                    value = config.model,
                    onValueChange = { v -> vm.updateText { it.copy(model = v) } },
                    label = provider.defaultModel,
                    useLabelAsPlaceholder = true,
                    modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp)
                )
                // 模型名手打容易错(大小写、前缀、日期后缀),直接从服务商拉一份来挑
                Row(
                    modifier = Modifier.fillMaxWidth().padding(bottom = 6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    val failed = modelList as? ModelListState.Failed
                    Text(
                        text = failed?.message ?: "不确定模型名？可以从服务商获取列表",
                        fontSize = MiuixTheme.textStyles.footnote2.fontSize,
                        color = if (failed != null) Color(0xFFFF3B30)
                        else MiuixTheme.colorScheme.onBackgroundVariant,
                        modifier = Modifier.weight(1f).padding(end = 8.dp)
                    )
                    TextButton(
                        text = if (modelList is ModelListState.Loading) "获取中…" else "获取列表",
                        onClick = { vm.fetchModels() },
                        enabled = modelList !is ModelListState.Loading,
                        minWidth = 0.dp,
                        insideMargin = PaddingValues(horizontal = 14.dp, vertical = 8.dp)
                    )
                }
            }
        }

        item { SmallTitle("请求头") }
        item {
            Card(Modifier.fillMaxWidth(), insideMargin = CardContentPadding) {
                ConfigTextField(
                    value = config.customHeaders,
                    onValueChange = { v -> vm.updateText { it.copy(customHeaders = v) } },
                    label = "自定义请求头（每行 Key: Value）",
                    useLabelAsPlaceholder = true,
                    minLines = 2,
                    maxLines = 6,
                    modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp)
                )
                Text(
                    text = "会附加到所有 AI 请求；同名时覆盖默认头（如 Authorization）。" +
                        "也支持 JSON。例如：x-opencode-session: 你的会话 ID",
                    fontSize = MiuixTheme.textStyles.footnote2.fontSize,
                    color = MiuixTheme.colorScheme.onBackgroundVariant,
                    modifier = Modifier.padding(bottom = 8.dp)
                )
            }
        }

        item { SmallTitle("系统提示词") }
        item {
            Card(Modifier.fillMaxWidth(), insideMargin = CardContentPadding) {
                ConfigTextField(
                    value = config.systemPrompt,
                    onValueChange = { v -> vm.updateText { it.copy(systemPrompt = v) } },
                    label = "系统提示词（留空使用内置默认）",
                    useLabelAsPlaceholder = false,
                    minLines = 3,
                    // 不封顶的话长提示词会把输入框撑到几屏高，下面的测试连接按钮就够不着了
                    maxLines = 8,
                    modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp)
                )
                // 留空是「用默认」而不是「没有提示词」，这行得说出来 ——
                // 想改默认的人也得先能把它填进来看见。
                Row(
                    modifier = Modifier.fillMaxWidth().padding(bottom = 6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "留空时使用内置默认提示词（本机 agent 人设 + 行为准则）",
                        fontSize = MiuixTheme.textStyles.footnote2.fontSize,
                        color = MiuixTheme.colorScheme.onBackgroundVariant,
                        modifier = Modifier.weight(1f).padding(end = 8.dp)
                    )
                    TextButton(
                        text = "填入默认",
                        onClick = {
                            // 先放掉焦点,输入框才会接收这次外部改动(见 ConfigTextField)
                            focusManager.clearFocus()
                            vm.update { it.copy(systemPrompt = DEFAULT_SYSTEM_PROMPT) }
                        },
                        // 已经一字不差了再点没有任何效果，按钮就该是灰的
                        enabled = config.systemPrompt != DEFAULT_SYSTEM_PROMPT,
                        minWidth = 0.dp,
                        insideMargin = PaddingValues(horizontal = 14.dp, vertical = 8.dp)
                    )
                }
            }
        }

        item { SmallTitle("回答速度") }
        item {
            Card(Modifier.fillMaxWidth()) {
                val modes = Reasoning.options(provider)
                WindowDropdownPreference(
                    title = "推理强度",
                    items = modes.map { it.label },
                    selectedIndex = modes.indexOfFirst { it.key == config.reasoning }.coerceAtLeast(0),
                    onSelectedIndexChange = { i -> vm.update { it.copy(reasoning = modes[i].key) } }
                )
                Text(
                    text = "仅部分模型支持调整或关闭推理。如接口报错，请选跟随服务商。",
                    fontSize = MiuixTheme.textStyles.footnote2.fontSize,
                    color = MiuixTheme.colorScheme.onBackgroundVariant,
                    modifier = Modifier.padding(horizontal = CardHorizontalPadding, vertical = 8.dp)
                )
                SwitchPreference(
                    checked = config.filterTools,
                    onCheckedChange = { on -> vm.update { it.copy(filterTools = on) } },
                    title = "按需提供工具",
                    summary = "明确的单项查询只提供对应工具，其余问题保留全部已启用工具"
                )
                SwitchPreference(
                    checked = config.fastMode,
                    onCheckedChange = { on -> vm.update { it.copy(fastMode = on) } },
                    title = "极速模式",
                    summary = "精简内置提示，最多带最近两轮对话和五条记忆，保留自定义提示"
                )
                SwitchPreference(
                    checked = config.prewarm,
                    onCheckedChange = { on -> vm.update { it.copy(prewarm = on) } },
                    title = "提前准备连接",
                    summary = "唤醒时预解析模型域名并刷新已启用的 MCP 工具列表，会产生网络流量"
                )
                SwitchPreference(
                    checked = config.localAnswers,
                    onCheckedChange = { on -> vm.update { it.copy(localAnswers = on) } },
                    title = "本地直接回答",
                    summary = "手机电量、当前时间和媒体音量优先在本机查询，需启用对应工具，跳过模型与提示词"
                )
            }
        }

        item { SmallTitle("回复显示") }
        item {
            Card(Modifier.fillMaxWidth()) {
                SwitchPreference(
                    checked = config.showThinking,
                    onCheckedChange = { on -> vm.update { it.copy(showThinking = on) } },
                    title = "显示思考过程",
                    summary = "思考区域默认展开，内容可上下滑动，点击标题可收起"
                )
                Text(
                    text = "需要模型和接口提供思考内容；此开关只控制小爱卡片显示。返回的思考会保存到记录，可展开查看；语音只播报最终答案。",
                    fontSize = MiuixTheme.textStyles.footnote2.fontSize,
                    color = MiuixTheme.colorScheme.onBackgroundVariant,
                    modifier = Modifier.padding(horizontal = CardHorizontalPadding, vertical = 8.dp)
                )
            }
        }

        item { SmallTitle("对话上下文") }
        item {
            Card(Modifier.fillMaxWidth()) {
                SwitchPreference(
                    checked = config.contextEnabled,
                    onCheckedChange = { on -> vm.update { it.copy(contextEnabled = on) } },
                    title = "记住前几轮说过什么",
                    summary = "最近一小时内最多带 ${config.contextMaxTurns} 轮问答"
                )
                StepperRow(
                    title = "带几轮问答",
                    summary = "轮数越多，上下文越完整，token 和首字延迟也越高。",
                    value = "${config.contextMaxTurns} 轮",
                    enabled = config.contextEnabled,
                    canDecrease = config.contextMaxTurns > MIN_CONTEXT_TURNS,
                    canIncrease = config.contextMaxTurns < MAX_CONTEXT_TURNS,
                    onDecrease = {
                        vm.update {
                            it.copy(contextMaxTurns = (it.contextMaxTurns - 1).coerceAtLeast(MIN_CONTEXT_TURNS))
                        }
                    },
                    onIncrease = {
                        vm.update {
                            it.copy(contextMaxTurns = (it.contextMaxTurns + 1).coerceAtMost(MAX_CONTEXT_TURNS))
                        }
                    }
                )
                Text(
                    text = "关掉的话每句话都是独立的，模型看不到上一句。" +
                        "小爱进程被系统清理后上下文也会清空。",
                    fontSize = MiuixTheme.textStyles.footnote2.fontSize,
                    color = MiuixTheme.colorScheme.onBackgroundVariant,
                    modifier = Modifier.padding(horizontal = CardHorizontalPadding, vertical = 8.dp)
                )
            }
        }

        item { SmallTitle("工具执行") }
        item {
            Card(Modifier.fillMaxWidth()) {
                StepperRow(
                    title = "单轮工具调用上限",
                    summary = "一次提问里模型最多能连续调用多少次工具。调高能做完更长的任务，代价是跑偏时要等更久。",
                    value = "${config.maxToolRounds} 轮",
                    canDecrease = config.maxToolRounds > MIN_TOOL_ROUNDS,
                    canIncrease = config.maxToolRounds < MAX_TOOL_ROUNDS,
                    onDecrease = {
                        vm.update {
                            it.copy(maxToolRounds = (it.maxToolRounds - 10).coerceAtLeast(MIN_TOOL_ROUNDS))
                        }
                    },
                    onIncrease = {
                        vm.update {
                            it.copy(maxToolRounds = (it.maxToolRounds + 10).coerceAtMost(MAX_TOOL_ROUNDS))
                        }
                    }
                )
            }
        }

        item { SmallTitle("连通性") }
        item {
            Card(Modifier.fillMaxWidth(), insideMargin = CardContentPadding) {
                Column(Modifier.fillMaxWidth()) {
                    TextButton(
                        text = if (testState is TestState.Running) "测试中…" else "测试连接",
                        onClick = { vm.testConnection() },
                        enabled = testState !is TestState.Running,
                        modifier = Modifier.fillMaxWidth()
                    )
                    val (msg, color) = when (val s = testState) {
                        is TestState.Ok -> "测试OK（${formatSeconds(s.elapsedMs)}）：${s.reply}" to Color(0xFF34C759)
                        is TestState.Failed -> "失败：${s.message}" to Color(0xFFFF3B30)
                        else -> null to Color.Unspecified
                    }
                    if (msg != null) {
                        Text(
                            text = msg,
                            color = color,
                            fontSize = MiuixTheme.textStyles.footnote1.fontSize,
                            modifier = Modifier.padding(vertical = 8.dp)
                        )
                    }
                }
            }
        }
        }
    }

    (modelList as? ModelListState.Loaded)?.let { loaded ->
        ModelPickerDialog(
            models = loaded.models,
            current = config.effectiveModel,
            onPick = { id ->
                // 先放掉焦点,模型输入框才会接收这次外部改动(见 ConfigTextField)
                focusManager.clearFocus()
                vm.update { it.copy(model = id) }
                vm.dismissModelList()
            },
            onDismiss = { vm.dismissModelList() }
        )
    }
}

/** 配置页的「− N +」计数行。 */
@Composable
private fun StepperRow(
    title: String,
    summary: String,
    value: String,
    canDecrease: Boolean,
    canIncrease: Boolean,
    onDecrease: () -> Unit,
    onIncrease: () -> Unit,
    enabled: Boolean = true
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = CardHorizontalPadding, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f).padding(end = 8.dp)) {
            Text(title)
            Text(
                text = summary,
                fontSize = MiuixTheme.textStyles.footnote2.fontSize,
                color = MiuixTheme.colorScheme.onBackgroundVariant
            )
        }
        TextButton(
            text = "−",
            onClick = onDecrease,
            enabled = enabled && canDecrease,
            minWidth = 0.dp,
            insideMargin = PaddingValues(horizontal = 14.dp, vertical = 8.dp)
        )
        Text(
            text = value,
            modifier = Modifier.padding(horizontal = 10.dp)
        )
        TextButton(
            text = "+",
            onClick = onIncrease,
            enabled = enabled && canIncrease,
            minWidth = 0.dp,
            insideMargin = PaddingValues(horizontal = 14.dp, vertical = 8.dp)
        )
    }
}

/** 1834 → "1.8 秒"。 */
private fun formatSeconds(ms: Long): String =
    String.format(Locale.US, "%.1f 秒", ms / 1000.0)
