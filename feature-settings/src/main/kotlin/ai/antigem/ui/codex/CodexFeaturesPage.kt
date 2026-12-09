package ai.antigem.ui.codex

import ai.antigem.data.agent.codex.CodexChatBackend
import ai.antigem.theme.AntiGemDesign
import ai.antigem.ui.designsystem.*
import ai.antigem.ui.settings.SettingsContentCard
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
    }
    LaunchedEffect(backend) { reload() }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).navigationBarsPadding().padding(SettingsDesign.PageGutter),
        verticalArrangement = Arrangement.spacedBy(SettingsDesign.GroupSpacing)) {
        SettingsContentCard {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("实验功能", style = AntiGemDesign.typography.rowTitle, modifier = Modifier.weight(1f))
                DsIconButton(icon = DsRoundedIcons.Refresh, label = "刷新", enabled = !busy, loading = busy,
                    onClick = { scope.launch { reload() } })
            }
            Text("更改对新会话生效。",
                style = AntiGemDesign.typography.rowSubtitle)
            notice?.let { DsHintBanner(text = it, tone = noticeTone) }
            if (!busy && features?.none { it.stage == "beta" } == true)
                DsEmptyState(icon = DsRoundedIcons.Settings, title = "此版本未公开可配置的实验功能", kind = DsEmptyStateKind.INLINE)
        }
        val betaFeatures = features.orEmpty().filter { it.stage == "beta" }
        if (betaFeatures.isNotEmpty()) {
            SettingsContentCard {
                betaFeatures.forEachIndexed { idx, feature ->
                    val required = policy?.featureRequirements?.get(feature.name)
                    if (idx > 0) ai.antigem.ui.designsystem.DsHairlineDivider()
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(feature.title.ifBlank { feature.name }, style = AntiGemDesign.typography.rowTitle)
                            if (feature.description.isNotBlank()) Text(feature.description, style = AntiGemDesign.typography.rowSubtitle)
                            Text(
                                "默认${if (feature.defaultEnabled) "开启" else "关闭"}" +
                                    if (required != null) " · 受策略锁定" else "",
                                style = AntiGemDesign.typography.rowSubtitle
                            )
                        }
                        ai.antigem.ui.designsystem.DsSwitch(
                            checked = feature.enabled,
                            enabled = !busy && required == null,
                            onCheckedChange = { pending = feature }
                        )
                    }
                }
            }
        }
        var showPolicy by remember { mutableStateOf(false) }
        SettingsContentCard {
            ai.antigem.ui.designsystem.DsSettingsRow(
                title = "查看生效策略详情",
                expanded = showPolicy,
                onClick = { showPolicy = !showPolicy }
            )
            ai.antigem.ui.designsystem.DsExpandableContent(expanded = showPolicy) {
                Column(Modifier.fillMaxWidth().padding(top = 6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    policy?.let { snapshot ->
                        snapshot.restrictions.forEach { (key, value) ->
                            Text(key, style = AntiGemDesign.typography.rowTitle)
                            Text(value, style = AntiGemDesign.typography.rowSubtitle)
                        }
                        snapshot.profiles?.forEach { profile ->
                            Text(codexNativeProfileLabel(profile.id) + if (profile.allowed) " · 可用" else " · 受限制", style = AntiGemDesign.typography.rowTitle)
                            Text(codexNativeProfileDescription(profile.id, profile.description), style = AntiGemDesign.typography.rowSubtitle)
                        }
                        snapshot.diagnostics.forEach { Text(it, style = AntiGemDesign.typography.rowSubtitle) }
                        if (snapshot.restrictions.isEmpty() && snapshot.profiles?.isEmpty() == true && snapshot.diagnostics.isEmpty())
                            Text("未发现额外限制", style = AntiGemDesign.typography.rowSubtitle)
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
