package io.mo.xiaoaiplug.ui.config

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.mo.xiaoaiplug.config.Tools
import io.mo.xiaoaiplug.ui.ConfigViewModel
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.preference.SwitchPreference
import top.yukonga.miuix.kmp.preference.WindowDropdownPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
fun ToolsScreen(vm: ConfigViewModel, bottomInset: Dp, onBack: () -> Unit) {
    val config by vm.config.collectAsStateWithLifecycle()
    var keyword by remember { mutableStateOf("") }

    val enabledNames = remember(config.enabledTools) {
        Tools.enabled(config.enabledTools).map { it.name }.toSet()
    }

    fun setEnabled(name: String, on: Boolean) {
        // 「全勾选时也存显式列表」那条语义已经收进 Tools.withEnabled ——
        // 记忆页的「个性化录入」开关写的是同一份 csv，逻辑必须共用一份。
        vm.update { it.copy(enabledTools = Tools.withEnabled(it.enabledTools, name, on)) }
    }

    val matched = remember(keyword) {
        val k = keyword.trim()
        if (k.isEmpty()) Tools.ALL
        else Tools.ALL.filter {
            it.name.contains(k, true) || it.description.contains(k, true)
        }
    }
    val readOnly = matched.filter { !it.mutating }
    val mutating = matched.filter { it.mutating }

    SubScreen(title = "工具", bottomInset = bottomInset, onBack = onBack) {
        item {
            Card(Modifier.fillMaxWidth()) {
                SwitchPreference(
                    checked = config.useNativeTools,
                    onCheckedChange = { on -> vm.update { it.copy(useNativeTools = on) } },
                    title = "原生 function calling",
                    summary = "比让模型在正文里写标记可靠得多；端点不支持时会自动降级"
                )
            }
        }

        item { SmallTitle("图像理解（视觉）") }
        item {
            Card(Modifier.fillMaxWidth()) {
                SwitchPreference(
                    checked = config.visionEnabled,
                    onCheckedChange = { on -> vm.update { it.copy(visionEnabled = on) } },
                    title = "允许模型截图看屏幕",
                    summary = "默认关闭；密码框、支付/银行/验证码页面仍会被拦截。一张 1080p 截图约 1600 token"
                )
            }
        }

        item {
            Text(
                text = "已启用 ${enabledNames.size}/${Tools.ALL.size}",
                fontSize = MiuixTheme.textStyles.footnote1.fontSize,
                color = MiuixTheme.colorScheme.onBackgroundVariant,
                modifier = Modifier.padding(start = 12.dp, top = 8.dp, bottom = 4.dp)
            )
        }
        item {
            // 不再套 Card：TextButton 自带灰底，外面再包一层 Card 的灰底就是两层
            // 叠在一起，两颗按钮竖排还会圆角相接，糊成一块分不清是一个控件还是两个。
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                TextButton(
                    text = "全部启用",
                    onClick = {
                        vm.update { c ->
                            c.copy(enabledTools = Tools.ALL.joinToString(",") { it.name })
                        }
                    },
                    modifier = Modifier.weight(1f)
                )
                TextButton(
                    text = "全部关闭",
                    onClick = { vm.update { it.copy(enabledTools = Tools.NONE) } },
                    modifier = Modifier.weight(1f)
                )
            }
        }

        // 搜索框紧贴它要过滤的那份列表，放在批量开关下面
        item {
            TextField(
                value = keyword,
                onValueChange = { keyword = it },
                label = "搜索工具",
                useLabelAsPlaceholder = true,
                singleLine = true,
                modifier = Modifier.fillMaxWidth().padding(top = 12.dp)
            )
        }
        // root 权限提示
        item {
            Card(Modifier.fillMaxWidth().padding(top = 8.dp)) {
                Text(
                    text = "⚠️ 某些工具需要在root管理器中授权超级小爱root后才能调用,风险自行掂量",
                    fontSize = MiuixTheme.textStyles.footnote2.fontSize,
                    color = MiuixTheme.colorScheme.onBackgroundVariant,
                    modifier = Modifier.padding(12.dp)
                )
            }
        }

        // run_shell 安全策略:只在 run_shell 开着时才有意义,关了就不显示这块。
        // 索引顺序必须和 SHELL_POLICY_KEYS 对齐(0=全开 1=仅只读 2=询问 3=禁用)。
        if (Tools.RUN_SHELL in enabledNames) {
            item { SmallTitle("run_shell 安全策略") }
            item {
                Card(Modifier.fillMaxWidth()) {
                    val curIdx = SHELL_POLICY_KEYS.indexOf(
                        Tools.ShellPolicy.fromKey(config.shellPolicy).name.lowercase()
                    ).coerceAtLeast(0)
                    WindowDropdownPreference(
                        title = "shell 命令策略",
                        summary = SHELL_POLICY_SUMMARIES[curIdx],
                        items = SHELL_POLICY_LABELS,
                        selectedIndex = curIdx,
                        onSelectedIndexChange = { i ->
                            vm.update { it.copy(shellPolicy = SHELL_POLICY_KEYS[i]) }
                        }
                    )
                }
            }
        }

        if (readOnly.isNotEmpty()) {
            item { SmallTitle("只读") }
            item {
                Card(Modifier.fillMaxWidth()) {
                    readOnly.forEach { spec ->
                        SwitchPreference(
                            checked = spec.name in enabledNames,
                            onCheckedChange = { on -> setEnabled(spec.name, on) },
                            title = spec.name,
                            summary = spec.description
                        )
                    }
                }
            }
        }

        if (mutating.isNotEmpty()) {
            item { SmallTitle("会改变设备状态（慎用）") }
            item {
                Card(Modifier.fillMaxWidth()) {
                    mutating.forEach { spec ->
                        SwitchPreference(
                            checked = spec.name in enabledNames,
                            onCheckedChange = { on -> setEnabled(spec.name, on) },
                            title = spec.name,
                            summary = spec.description
                        )
                    }
                }
            }
        }

        if (matched.isEmpty()) {
            item {
                Text(
                    text = "没有匹配「$keyword」的工具",
                    color = MiuixTheme.colorScheme.onBackgroundVariant,
                    modifier = Modifier.padding(16.dp)
                )
            }
        }
    }
}

// 四项一一对应,顺序即下拉索引。key 存进 config.shellPolicy(见 Tools.ShellPolicy.fromKey)。
private val SHELL_POLICY_KEYS = listOf("full", "readonly", "ask", "disabled")
private val SHELL_POLICY_LABELS = listOf("全开", "仅只读", "询问", "禁用")
private val SHELL_POLICY_SUMMARIES = listOf(
    "允许执行任意命令（写命令仍只在本模块接管本轮时才执行）",
    "只放行查询类命令，会改设备状态的一律拒绝（推荐）",
    "每次执行 shell 命令前在超级岛上确认，由你决定是否执行（毁灭性命令仍硬拦）",
    "完全禁用 run_shell，模型只能用专用工具"
)
