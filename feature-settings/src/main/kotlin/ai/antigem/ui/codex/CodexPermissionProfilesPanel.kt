package ai.antigem.ui.codex

import ai.antigem.core.resources.R
import androidx.compose.ui.platform.LocalResources
import ai.antigem.data.agent.codex.CodexChatBackend
import ai.antigem.data.agent.codex.CodexPreferences
import ai.antigem.domain.model.Conversation
import ai.antigem.theme.AgclioDesign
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
    val res = LocalResources.current
    val conversation by backend.currentConversation.collectAsState()
    val active = conversation?.takeIf { it.agent == ai.antigem.domain.model.AgentKind.CODEX && it.acpProvider == null && !it.paseo }
    if (active == null) {
        DsEmptyState(
            icon = DsRoundedIcons.Security,
            title = res.getString(R.string.codex_preset_open),
            subtitle = res.getString(R.string.codex_preset_open_hint),
            kind = DsEmptyStateKind.INLINE
        )
        return
    }
    key(backend, active.id, active.workingDirectory, active.workspaceUri) { CodexPermissionContent(backend, active) }
}

@Composable
private fun CodexPermissionContent(backend: CodexChatBackend, active: Conversation) {
    val res = LocalResources.current
    val scope = rememberCoroutineScope()
    val mode by backend.permissionMode.collectAsState()
    val selected = CodexPreferences.nativeProfileId(mode)
    val effective by backend.effectivePermission.collectAsState()
    var profiles by remember { mutableStateOf<List<CodexChatBackend.NativePermissionProfile>?>(null) }
    var legacyModes by remember { mutableStateOf<List<String>>(emptyList()) }
    var busy by remember { mutableStateOf(false) }
    var failure by remember { mutableStateOf<String?>(null) }
    var failureDetail by remember { mutableStateOf<String?>(null) }
    var pending by remember { mutableStateOf<CodexChatBackend.NativePermissionProfile?>(null) }
    var reviewRequired by remember { mutableStateOf(backend.nativePermissionNeedsReview()) }
    suspend fun reload() {
        busy = true
        failure = null
        failureDetail = null
        try {
            backend.nativePolicy().onSuccess {
                profiles = it.profiles
                reviewRequired = backend.nativePermissionNeedsReview()
                legacyModes = if (it.profiles != null) emptyList() else
                    backend.resolvePermissionCatalog(it, mode, reviewRequired)
                        ?.options.orEmpty().filter { option -> option.supported }.map { option -> option.id }
                if (it.profiles == null && legacyModes.isEmpty()) failure = res.getString(R.string.codex_preset_not_ready)
            }.onFailure { profiles = null; legacyModes = emptyList(); failureDetail = it.message; failure = res.getString(R.string.codex_preset_read_error) }
        } finally { busy = false }
    }
    LaunchedEffect(backend, active.id, active.workingDirectory) { profiles = null; legacyModes = emptyList(); reload() }

    val allowedProfiles = remember(profiles) { profiles.orEmpty().filter { it.allowed } }
    val disallowedProfiles = remember(profiles) { profiles.orEmpty().filterNot { it.allowed } }
    val needsReview = selected != null && (reviewRequired || backend.nativePermissionNeedsReview())
    val actual = effective?.takeIf { it.threadId == active.id }

    Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(res.getString(R.string.codex_preset_title), style = AgclioDesign.typography.rowTitle)
                val statusSummary = when {
                    actual != null -> listOfNotNull(
                        actual.profileId?.let { res.getString(R.string.codex_preset_active, res.codexNativeProfileLabel(it)) },
                        actual.approvalPolicy?.let { res.codexApprovalPolicyLabel(it) },
                        actual.sandboxType?.let { res.codexSandboxTypeLabel(it) }
                    ).joinToString(" · ").ifBlank { res.getString(R.string.codex_preset_applied) }
                    selected != null -> res.getString(R.string.codex_preset_selected, res.codexNativeProfileLabel(selected))
                    else -> res.getString(R.string.codex_preset_hint)
                }
                Text(
                    statusSummary,
                    style = AgclioDesign.typography.rowSubtitle,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        failure?.let { ai.antigem.ui.settings.CliIssueSummary(it, failureDetail) }

        if (needsReview && selected != null) {
            DsHintBanner(
                text = res.getString(R.string.codex_preset_confirm_again, res.codexNativeProfileLabel(selected)),
                tone = DsStatusTone.WARNING
            )
        } else if (selected != null && actual?.profileId != null && actual.profileId != selected) {
            DsHintBanner(
                text = res.getString(R.string.codex_preset_changed, res.codexNativeProfileLabel(selected)),
                tone = DsStatusTone.NEUTRAL
            )
        }

        if (disallowedProfiles.isNotEmpty()) {
            val restrictedNames = disallowedProfiles.joinToString(" · ") { res.codexNativeProfileLabel(it.id) }
            DsHintBanner(
                text = res.getString(R.string.codex_preset_restricted, restrictedNames),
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
                        title = res.getString(R.string.codex_preset_follow),
                        subtitle = res.getString(R.string.codex_preset_follow_hint),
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
                        title = res.codexNativeProfileLabel(profile.id),
                        subtitle = res.codexNativeProfileDescription(profile.id, profile.description),
                        showChevron = false,
                        enabled = !busy && profile.allowed,
                        trailingText = if (isPendingConfirm) res.getString(R.string.codex_preset_pending) else null,
                        trailing = if (isSelected) { { DsSelectionCheck() } } else null,
                        onClick = { pending = profile }
                    )
                }
            }
        } else if (!busy && profiles?.isEmpty() == true) {
            DsEmptyState(
                icon = DsRoundedIcons.Security,
                title = res.getString(R.string.codex_preset_empty),
                kind = DsEmptyStateKind.INLINE
            )
        }
    }

    pending?.let { profile ->
        val label = res.codexNativeProfileLabel(profile.id)
        val desc = res.codexNativeProfileDescription(profile.id, profile.description)
        DsConfirmDialog(
            title = res.getString(R.string.codex_preset_change_to, label),
            message = res.getString(R.string.codex_preset_change_hint, desc),
            confirmLabel = res.getString(R.string.codex_preset_confirm),
            dismissLabel = res.getString(android.R.string.cancel),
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
                                    failureDetail = it.message; failure = res.getString(R.string.codex_preset_change_error)
                                    reviewRequired = backend.nativePermissionNeedsReview()
                                }
                        } finally { busy = false }
                    }
                }
            }
        )
    }
}
