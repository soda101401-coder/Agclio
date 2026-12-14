package ai.antigem.ui.codex
import ai.antigem.ui.settings.SettingsPageBody

import ai.antigem.data.agent.codex.CodexChatBackend
import ai.antigem.data.agent.codex.CodexContextSettings
import ai.antigem.data.agent.codex.readContextSettings
import ai.antigem.data.agent.codex.writeContextSettings
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.designsystem.*
import ai.antigem.ui.settings.SettingsContentCard
import ai.antigem.ui.settings.SettingsSection
import ai.antigem.ui.settings.rememberSettingsOperation
import ai.antigem.ui.settings.SettingsDesign
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

@Composable
internal fun CodexFeaturesPage(backend: CodexChatBackend, settingsTarget: String = backend.mcpSettingsTarget()) {
    val scope = rememberCoroutineScope()
    var features by remember { mutableStateOf<List<CodexChatBackend.NativeFeature>?>(null) }
    var policy by remember { mutableStateOf<CodexChatBackend.NativePolicy?>(null) }
    var contextSettings by remember { mutableStateOf<CodexContextSettings?>(null) }
    var contextWindowInput by remember { mutableStateOf("") }
    var autoCompactInput by remember { mutableStateOf("") }
    var contextMessage by remember { mutableStateOf<String?>(null) }
    var contextMessageTone by remember { mutableStateOf(DsStatusTone.SUCCESS) }
    val operation = rememberSettingsOperation(backend)
    val busy by operation.busy
    var notice by remember { mutableStateOf<String?>(null) }
    var noticeTone by remember { mutableStateOf(DsStatusTone.DANGER) }
    var pending by remember { mutableStateOf<CodexChatBackend.NativeFeature?>(null) }
    suspend fun reload() = operation.run {
        notice = null
        noticeTone = DsStatusTone.DANGER
        backend.nativeFeatures(settingsTarget = settingsTarget).onSuccess { features = it }.onFailure {
            features = null
            notice = it.message ?: "无法读取功能开关"
        }
        backend.nativePolicy(settingsTarget = settingsTarget).onSuccess { policy = it }.onFailure {
            policy = null
            notice = listOfNotNull(notice, it.message).joinToString("\n")
        }
        backend.readContextSettings(settingsTarget = settingsTarget).onSuccess { loaded ->
            contextSettings = loaded
            contextWindowInput = loaded.modelContextWindow?.toString().orEmpty()
            autoCompactInput = loaded.autoCompactTokenLimit?.toString().orEmpty()
        }
    }
    LaunchedEffect(backend) { reload() }
    SettingsPageBody {
        SettingsSection(
            title = "上下文容量与自动压缩",
            footer = "对应 Codex config.toml 的 model_context_window 与 model_auto_compact_token_limit，留空表示使用模型默认值。"
        ) {
            SettingsContentCard {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    DsTextField(
                        value = contextWindowInput,
                        onValueChange = { contextWindowInput = it.filter(Char::isDigit); contextMessage = null },
                        label = "上下文容量上限（tokens，留空为默认）",
                        placeholder = "例如 1000000",
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        listOf("默认" to "", "200K" to "200000", "400K" to "400000", "1M" to "1000000").forEach { (label, raw) ->
                            DsButton(
                                text = label,
                                kind = if (contextWindowInput == raw) DsButtonKind.PRIMARY else DsButtonKind.SECONDARY,
                                enabled = !busy,
                                onClick = { contextWindowInput = raw; contextMessage = null },
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                    DsTextField(
                        value = autoCompactInput,
                        onValueChange = { autoCompactInput = it.filter(Char::isDigit); contextMessage = null },
                        label = "自动压缩阈值（tokens，留空为默认约 90%）",
                        placeholder = "例如 900000",
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        listOf("默认" to "", "150K" to "150000", "300K" to "300000", "800K" to "800000").forEach { (label, raw) ->
                            DsButton(
                                text = label,
                                kind = if (autoCompactInput == raw) DsButtonKind.PRIMARY else DsButtonKind.SECONDARY,
                                enabled = !busy,
                                onClick = { autoCompactInput = raw; contextMessage = null },
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                    contextMessage?.let { DsHintBanner(text = it, tone = contextMessageTone) }
                    DsActionPair(
                        secondaryLabel = "恢复默认",
                        primaryLabel = "保存配置",
                        secondaryEnabled = !busy && (contextWindowInput.isNotEmpty() || autoCompactInput.isNotEmpty() ||
                            contextSettings?.modelContextWindow != null || contextSettings?.autoCompactTokenLimit != null),
                        primaryEnabled = !busy,
                        onSecondary = {
                            scope.launch {
                                operation.run {
                                    backend.writeContextSettings(null, null, settingsTarget)
                                        .onSuccess { saved ->
                                            contextSettings = saved
                                            contextWindowInput = ""
                                            autoCompactInput = ""
                                            contextMessageTone = DsStatusTone.SUCCESS
                                            contextMessage = "已恢复为模型默认值"
                                        }
                                        .onFailure { err ->
                                            contextMessageTone = DsStatusTone.DANGER
                                            contextMessage = err.message ?: "重置失败"
                                        }
                                }
                            }
                        },
                        onPrimary = {
                            val windowVal = contextWindowInput.trim().takeIf { it.isNotEmpty() }?.toLongOrNull()
                            val compactVal = autoCompactInput.trim().takeIf { it.isNotEmpty() }?.toLongOrNull()
                            scope.launch {
                                operation.run {
                                    backend.writeContextSettings(windowVal, compactVal, settingsTarget)
                                        .onSuccess { saved ->
                                            contextSettings = saved
                                            contextWindowInput = saved.modelContextWindow?.toString().orEmpty()
                                            autoCompactInput = saved.autoCompactTokenLimit?.toString().orEmpty()
                                            contextMessageTone = DsStatusTone.SUCCESS
                                            contextMessage = "已写入 Codex config.toml 并生效"
                                        }
                                        .onFailure { err ->
                                            contextMessageTone = DsStatusTone.DANGER
                                            contextMessage = err.message ?: "保存失败"
                                        }
                                }
                            }
                        },
                    )
                }
            }
        }
        val betaFeatures = features.orEmpty().filter { it.stage == "beta" }
        SettingsSection(
            title = "实验功能",
            footer = if (betaFeatures.isNotEmpty()) "更改对新会话生效。" else null
        ) {
            notice?.let { DsHintBanner(text = it, tone = noticeTone) }
            if (betaFeatures.isNotEmpty()) {
                DsSettingsGroup(count = betaFeatures.size) { idx ->
                    val feature = betaFeatures[idx]
                    val required = policy?.featureRequirements?.get(feature.name)
                    val statusNote = "默认${if (feature.defaultEnabled) "开启" else "关闭"}" +
                        if (required != null) " · 受策略锁定" else ""
                    val subtitle = listOfNotNull(
                        feature.description.takeIf { it.isNotBlank() },
                        statusNote
                    ).joinToString(" · ")
                    DsSettingsRow(
                        title = feature.title.ifBlank { feature.name },
                        subtitle = subtitle,
                        enabled = !busy && required == null,
                        onClick = { pending = feature },
                        trailing = {
                            DsSwitch(
                                checked = feature.enabled,
                                enabled = !busy && required == null,
                                onCheckedChange = { pending = feature }
                            )
                        }
                    )
                }
            } else if (!busy) {
                SettingsContentCard {
                    DsEmptyState(icon = DsRoundedIcons.Settings, title = "此版本未公开可配置的实验功能", kind = DsEmptyStateKind.INLINE)
                }
            }
        }
        var showPolicy by remember { mutableStateOf(false) }
        DsGroupedCard {
            DsSettingsRow(
                title = "查看生效策略详情",
                expanded = showPolicy,
                onClick = { showPolicy = !showPolicy }
            )
            DsExpandableContent(expanded = showPolicy) {
                DsHairlineDivider()
                Column(
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    policy?.let { snapshot ->
                        snapshot.restrictions.forEach { (key, value) ->
                            Text(key, style = AgclioDesign.typography.rowTitle)
                            Text(value, style = AgclioDesign.typography.rowSubtitle)
                        }
                        snapshot.profiles?.forEach { profile ->
                            Text(codexNativeProfileLabel(profile.id) + if (profile.allowed) " · 可用" else " · 受限制", style = AgclioDesign.typography.rowTitle)
                            Text(codexNativeProfileDescription(profile.id, profile.description), style = AgclioDesign.typography.rowSubtitle)
                        }
                        snapshot.diagnostics.forEach { Text(it, style = AgclioDesign.typography.rowSubtitle) }
                        if (snapshot.restrictions.isEmpty() && snapshot.profiles?.isEmpty() == true && snapshot.diagnostics.isEmpty())
                            Text("未发现额外限制", style = AgclioDesign.typography.rowSubtitle)
                    }
                }
            }
        }
    }
    pending?.let { feature ->
        DsConfirmDialog(title = feature.title, message = "将修改 Codex 用户配置，并重新读取实际生效的状态。",
            confirmLabel = if (feature.enabled) "停用" else "启用", dismissLabel = "取消",
            confirmEnabled = !busy, onDismiss = { pending = null }, onConfirm = {
                pending = null
                scope.launch {
                    operation.run {
                    notice = null
                    noticeTone = DsStatusTone.DANGER
                    backend.setNativeFeature(feature.name, !feature.enabled, settingsTarget).onSuccess {
                        features = it.features
                        if (it.overridden) {
                            noticeTone = DsStatusTone.WARNING
                            notice = "已保存，但受到更高优先级配置覆盖。"
                        }
                    }.onFailure {
                        notice = (it.message ?: "写入失败") + "；请刷新确认实际状态后重试。"
                        features = null
                    }
                    }
                }
            })
    }
}
