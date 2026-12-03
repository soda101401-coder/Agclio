package ai.antigem.ui.codex

import ai.antigem.data.agent.codex.CodexChatBackend
import ai.antigem.data.agent.codex.CodexPreferences
import ai.antigem.domain.model.Conversation
import ai.antigem.theme.AntiGemDesign
import ai.antigem.ui.designsystem.*
import ai.antigem.ui.settings.SettingsContentCard
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import kotlinx.coroutines.launch

@Composable
fun CodexPermissionProfilesPanel(backend: CodexChatBackend) {
    val conversation by backend.currentConversation.collectAsState()
    val active = conversation?.takeIf { it.agent == ai.antigem.domain.model.AgentKind.CODEX && it.acpProvider == null && !it.paseo && it.siwcAccountId == null }
    if (active == null) {
        Text("打开 Codex 会话后可查看和修改该会话的权限。", style = AntiGemDesign.typography.rowSubtitle)
        return
    }
    key(backend, active.id, active.workingDirectory, active.workspaceUri) { CodexPermissionContent(backend, active) }
}

@Composable
private fun CodexPermissionContent(backend: CodexChatBackend, active: Conversation) {
    val scope = rememberCoroutineScope()
    val mode by backend.permissionMode.collectAsState()
    val selected = CodexPreferences.nativeProfileId(mode)
    val effective by backend.effectivePermission.collectAsState()
    var profiles by remember { mutableStateOf<List<CodexChatBackend.NativePermissionProfile>?>(null) }
    var legacyModes by remember { mutableStateOf<List<String>>(emptyList()) }
    var busy by remember { mutableStateOf(false) }
    var failure by remember { mutableStateOf<String?>(null) }
    var pending by remember { mutableStateOf<CodexChatBackend.NativePermissionProfile?>(null) }
    var reviewRequired by remember { mutableStateOf(backend.nativePermissionNeedsReview()) }
    suspend fun reload() {
        busy = true
        failure = null
        try {
            backend.nativePolicy().onSuccess {
                profiles = it.profiles
                reviewRequired = backend.nativePermissionNeedsReview()
                legacyModes = if (it.profiles != null) emptyList() else {
                    val context = org.json.JSONObject().put("currentMode", mode)
                        .put("diagnostics", org.json.JSONArray(it.diagnostics))
                        .put("restrictions", org.json.JSONObject().apply {
                            it.restrictions.forEach { (k, v) -> put(k, v) }
                        })
                    ai.antigem.data.local.RustPermissionManager.catalog(source = "codex", codexContext = context)
                        ?.options.orEmpty().filter { option -> option.supported }.map { option -> option.id }
                }
                if (it.profiles == null && legacyModes.isEmpty()) failure = "未返回可用权限配置"
            }.onFailure { profiles = null; legacyModes = emptyList(); failure = it.message ?: "无法读取权限配置" }
        } finally { busy = false }
    }
    LaunchedEffect(backend, active.id, active.workingDirectory) { profiles = null; legacyModes = emptyList(); reload() }
    SettingsContentCard {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("官方权限配置", style = AntiGemDesign.typography.rowTitle, modifier = Modifier.weight(1f))
            DsIconButton(icon = DsRoundedIcons.Refresh, label = "刷新", enabled = !busy, loading = busy,
                onClick = { scope.launch { reload() } })
        }
        if (profiles.orEmpty().any { it.allowed } || legacyModes.isNotEmpty()) {
            DsButton(text = if (mode == "inherit") "跟随原生配置 · 已选择" else "跟随原生配置",
                kind = DsButtonKind.OUTLINE, enabled = !busy && mode != "inherit",
                onClick = { backend.setPermissionMode("inherit", expectedConversationId = active.id) })
        }
        if (legacyModes.isNotEmpty()) {
            Text("下一轮权限", style = AntiGemDesign.typography.rowTitle)
            ai.antigem.ui.settings.AgentModeSetting(legacyModes, mode,
                { codexModeLabel(it) }, { codexModeDescription(it) }, { backend.setPermissionMode(it, expectedConversationId = active.id) })
        }
        failure?.let { DsHintBanner(text = it, tone = DsStatusTone.DANGER) }
        selected?.let {
            Text("待应用选择：$it" + if (reviewRequired || backend.nativePermissionNeedsReview()) " · 需要重新确认" else "", style = AntiGemDesign.typography.rowSubtitle)
        }
        val actual = effective?.takeIf { it.threadId == active.id }
        if (actual == null) {
            DsHintBanner(text = "尚未收到当前会话的服务端权限状态。")
        } else {
            Text("最近一次服务端确认", style = AntiGemDesign.typography.rowTitle)
            Text(listOfNotNull(actual.profileId?.let { "权限配置：$it" },
                actual.approvalPolicy?.let { "审批：$it" },
                actual.sandboxType?.let { "沙箱：$it" }).joinToString(" · "),
                style = AntiGemDesign.typography.rowSubtitle)
            if (selected != null && actual.profileId != null && actual.profileId != selected)
                DsHintBanner(text = "当前生效配置与待应用选择不同。", tone = DsStatusTone.WARNING)
        }
        if (!busy && profiles?.isEmpty() == true)
            DsEmptyState(icon = DsRoundedIcons.Security, title = "没有可用的原生权限配置", kind = DsEmptyStateKind.INLINE)
        profiles.orEmpty().filter { it.allowed }.forEach { profile ->
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(profile.id, style = AntiGemDesign.typography.rowTitle)
                    profile.description?.let { Text(it, style = AntiGemDesign.typography.rowSubtitle) }
                }
                DsButton(text = if (selected == profile.id && !reviewRequired) "已选择" else "选择",
                    kind = DsButtonKind.OUTLINE, enabled = !busy && profile.allowed,
                    onClick = { pending = profile })
            }
        }
    }
    pending?.let { profile ->
        DsConfirmDialog(title = "选择官方权限配置", message = profile.id + "。后续发送时使用服务端配置，不再附加旧沙箱参数。",
            confirmLabel = "选择", dismissLabel = "取消", confirmEnabled = !busy,
            onDismiss = { pending = null }, onConfirm = {
                pending = null
                if (!busy) {
                    busy = true
                    scope.launch {
                        try {
                            failure = null
                            backend.setNativePermissionProfile(profile.id, expectedConversationId = active.id)
                                .onSuccess { reviewRequired = false }
                                .onFailure { failure = it.message ?: "无法选择配置"; reviewRequired = backend.nativePermissionNeedsReview() }
                        } finally { busy = false }
                    }
                }
            })
    }
}
