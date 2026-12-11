package ai.antigem.ui.codex

import ai.antigem.data.agent.codex.CodexChatBackend
import ai.antigem.data.agent.codex.CodexPreferences
import ai.antigem.domain.model.Conversation
import ai.antigem.theme.AntiGemDesign
import ai.antigem.ui.designsystem.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

@Composable
fun CodexPermissionProfilesPanel(backend: CodexChatBackend) {
    val conversation by backend.currentConversation.collectAsState()
    val active = conversation?.takeIf { it.agent == ai.antigem.domain.model.AgentKind.CODEX && it.acpProvider == null && !it.paseo }
    if (active == null) {
        DsEmptyState(
            icon = DsRoundedIcons.Security,
            title = "先打开一个 Codex 对话",
            subtitle = "权限按当前会话生效，打开任意 Codex 会话后即可在这里调整。",
            kind = DsEmptyStateKind.INLINE
        )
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
                legacyModes = if (it.profiles != null) emptyList() else
                    backend.resolvePermissionCatalog(it, mode, reviewRequired)
                        ?.options.orEmpty().filter { option -> option.supported }.map { option -> option.id }
                if (it.profiles == null && legacyModes.isEmpty()) failure = "暂未读取到可用的权限选项"
            }.onFailure { profiles = null; legacyModes = emptyList(); failure = it.message ?: "无法读取权限配置" }
        } finally { busy = false }
    }
    LaunchedEffect(backend, active.id, active.workingDirectory) { profiles = null; legacyModes = emptyList(); reload() }

    val allowedProfiles = remember(profiles) { profiles.orEmpty().filter { it.allowed } }
    val disallowedProfiles = remember(profiles) { profiles.orEmpty().filterNot { it.allowed } }
    val needsReview = selected != null && (reviewRequired || backend.nativePermissionNeedsReview())
    val actual = effective?.takeIf { it.threadId == active.id }

    Column(verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.md)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("操作权限", style = AntiGemDesign.typography.rowTitle)
                val statusSummary = when {
                    actual != null -> listOfNotNull(
                        actual.profileId?.let { "当前生效：${codexNativeProfileLabel(it)}" },
                        actual.approvalPolicy?.let { codexApprovalPolicyLabel(it) },
                        actual.sandboxType?.let { codexSandboxTypeLabel(it) }
                    ).joinToString(" · ").ifBlank { "当前会话已应用所选权限" }
                    selected != null -> "已选「${codexNativeProfileLabel(selected)}」，发送下一条消息时生效"
                    else -> "控制 Codex 在当前会话中读写文件和运行命令的权限"
                }
                Text(
                    statusSummary,
                    style = AntiGemDesign.typography.rowSubtitle,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        failure?.let { DsHintBanner(text = it, tone = DsStatusTone.DANGER) }

        if (needsReview && selected != null) {
            DsHintBanner(
                text = "当前选择的「${codexNativeProfileLabel(selected)}」需要重新点击确认后才会生效。",
                tone = DsStatusTone.WARNING
            )
        } else if (selected != null && actual?.profileId != null && actual.profileId != selected) {
            DsHintBanner(
                text = "已切换为「${codexNativeProfileLabel(selected)}」，将在发送下一条消息时生效。",
                tone = DsStatusTone.NEUTRAL
            )
        }

        if (disallowedProfiles.isNotEmpty()) {
            val restrictedNames = disallowedProfiles.joinToString("、") { codexNativeProfileLabel(it.id) }
            DsHintBanner(
                text = "受当前项目或宿主策略限制，以下权限档位不可切换：$restrictedNames",
                tone = DsStatusTone.WARNING
            )
        }

        if (legacyModes.isNotEmpty()) {
            ai.antigem.ui.settings.AgentModeSetting(
                legacyModes,
                mode,
                { codexModeLabel(it) },
                { codexModeDescription(it) },
                { backend.setPermissionMode(it, expectedConversationId = active.id) }
            )
        } else if (allowedProfiles.isNotEmpty()) {
            DsSettingsGroup(allowedProfiles.size + 1) { index ->
                if (index == 0) {
                    val isInherit = mode == "inherit"
                    DsSettingsRow(
                        title = "跟随 Codex 默认设置",
                        subtitle = "使用 Codex 本身的默认权限，不在此会话单独覆盖",
                        showChevron = false,
                        enabled = !busy,
                        trailing = { if (isInherit) DsSelectionCheck() },
                        onClick = if (!isInherit) {
                            { backend.setPermissionMode("inherit", expectedConversationId = active.id) }
                        } else null
                    )
                } else {
                    val profile = allowedProfiles[index - 1]
                    val isSelected = selected == profile.id && !needsReview
                    val isPendingConfirm = selected == profile.id && needsReview
                    DsSettingsRow(
                        title = codexNativeProfileLabel(profile.id),
                        subtitle = codexNativeProfileDescription(profile.id, profile.description),
                        showChevron = false,
                        enabled = !busy && profile.allowed,
                        trailingText = if (isPendingConfirm) "待确认" else null,
                        trailing = if (isSelected) { { DsSelectionCheck() } } else null,
                        onClick = { pending = profile }
                    )
                }
            }
        } else if (!busy && profiles?.isEmpty() == true) {
            DsEmptyState(
                icon = DsRoundedIcons.Security,
                title = "没有可用的权限选项",
                kind = DsEmptyStateKind.INLINE
            )
        }
    }

    pending?.let { profile ->
        val label = codexNativeProfileLabel(profile.id)
        val desc = codexNativeProfileDescription(profile.id, profile.description)
        DsConfirmDialog(
            title = "切换为「$label」",
            message = "$desc\n\n切换后将在下一条消息生效。",
            confirmLabel = "确认切换",
            dismissLabel = "取消",
            confirmEnabled = !busy,
            onDismiss = { pending = null },
            onConfirm = {
                pending = null
                if (!busy) {
                    busy = true
                    scope.launch {
                        try {
                            failure = null
                            backend.setNativePermissionProfile(profile.id, expectedConversationId = active.id)
                                .onSuccess { reviewRequired = false }
                                .onFailure {
                                    failure = it.message ?: "无法切换权限模式"
                                    reviewRequired = backend.nativePermissionNeedsReview()
                                }
                        } finally { busy = false }
                    }
                }
            }
        )
    }
}
