package ai.antigem.ui.codex

import ai.antigem.data.agent.codex.CodexChatBackend
import ai.antigem.theme.AntiGemDesign
import ai.antigem.ui.designsystem.*
import ai.antigem.ui.settings.SettingsContentCard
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
internal fun CodexFeaturesPage(backend: CodexChatBackend) {
    val scope = rememberCoroutineScope()
    var features by remember { mutableStateOf<List<CodexChatBackend.NativeFeature>?>(null) }
    var policy by remember { mutableStateOf<CodexChatBackend.NativePolicy?>(null) }
    var busy by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf<String?>(null) }
    var noticeTone by remember { mutableStateOf(DsStatusTone.DANGER) }
    var pending by remember { mutableStateOf<CodexChatBackend.NativeFeature?>(null) }
    suspend fun reload() {
        busy = true
        notice = null
        noticeTone = DsStatusTone.DANGER
        try {
            backend.nativeFeatures().onSuccess { features = it }.onFailure {
                features = null
                notice = it.message ?: "无法读取功能开关"
            }
            backend.nativePolicy().onSuccess { policy = it }.onFailure {
                policy = null
                notice = listOfNotNull(notice, it.message).joinToString("\n")
            }
        } finally { busy = false }
    }
    LaunchedEffect(backend) { reload() }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(SettingsDesign.PageGutter),
        verticalArrangement = Arrangement.spacedBy(SettingsDesign.GroupSpacing)) {
        SettingsContentCard {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("实验功能", style = AntiGemDesign.typography.rowTitle, modifier = Modifier.weight(1f))
                DsIconButton(icon = DsRoundedIcons.Refresh, label = "刷新", enabled = !busy, loading = busy,
                    onClick = { scope.launch { reload() } })
            }
            Text("由 Codex 提供当前配置及默认值。设置面向新会话，项目和管理策略可能覆盖；不表示正在执行的任务已经切换。",
                style = AntiGemDesign.typography.rowSubtitle)
            notice?.let { DsHintBanner(text = it, tone = noticeTone) }
            if (!busy && features?.none { it.stage == "beta" } == true)
                DsEmptyState(icon = DsRoundedIcons.Settings, title = "此版本未公开可配置的实验功能", kind = DsEmptyStateKind.INLINE)
        }
        features.orEmpty().filter { it.stage == "beta" }.forEach { feature ->
            val required = policy?.featureRequirements?.get(feature.name)
            SettingsContentCard {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(feature.title, style = AntiGemDesign.typography.rowTitle)
                        Text(feature.name, style = AntiGemDesign.typography.rowSubtitle)
                        if (feature.description.isNotBlank()) Text(feature.description, style = AntiGemDesign.typography.rowSubtitle)
                        Text("默认：${if (feature.defaultEnabled) "开启" else "关闭"}" +
                            if (required != null) " · 受管理" else "", style = AntiGemDesign.typography.rowSubtitle)
                    }
                    DsButton(text = if (feature.enabled) "停用" else "启用", kind = DsButtonKind.OUTLINE,
                        enabled = !busy && required == null, onClick = { pending = feature })
                }
            }
        }
        SettingsContentCard {
            Text("有效权限策略", style = AntiGemDesign.typography.rowTitle)
            policy?.let { snapshot ->
                snapshot.restrictions.forEach { (key, value) ->
                    Text(key, style = AntiGemDesign.typography.rowTitle)
                    Text(value, style = AntiGemDesign.typography.rowSubtitle)
                }
                snapshot.profiles?.forEach { profile ->
                    Text(profile.id + if (profile.allowed) " · 可用" else " · 受限制", style = AntiGemDesign.typography.rowTitle)
                    profile.description?.let { Text(it, style = AntiGemDesign.typography.rowSubtitle) }
                }
                snapshot.diagnostics.forEach { Text(it, style = AntiGemDesign.typography.rowSubtitle) }
                if (snapshot.restrictions.isEmpty() && snapshot.profiles?.isEmpty() == true && snapshot.diagnostics.isEmpty())
                    Text("未发现额外限制", style = AntiGemDesign.typography.rowSubtitle)
            }
        }
    }
    pending?.let { feature ->
        DsConfirmDialog(title = feature.title, message = "将修改 Codex 用户配置，并重新读取实际生效的状态。",
            confirmLabel = if (feature.enabled) "停用" else "启用", dismissLabel = "取消",
            confirmEnabled = !busy, onDismiss = { pending = null }, onConfirm = {
                pending = null
                if (!busy) {
                    busy = true
                    scope.launch {
                        try {
                            notice = null
                            noticeTone = DsStatusTone.DANGER
                            backend.setNativeFeature(feature.name, !feature.enabled).onSuccess {
                                features = it.features
                                if (it.overridden) {
                                    noticeTone = DsStatusTone.WARNING
                                    notice = "已保存，但受到更高优先级配置覆盖。"
                                }
                            }.onFailure {
                                notice = (it.message ?: "写入失败") + "；请刷新确认实际状态后重试。"
                                features = null
                            }
                        } finally { busy = false }
                    }
                }
            })
    }
}
