package ai.antigem.ui.codex

import ai.antigem.core.resources.R
import androidx.compose.ui.platform.LocalResources
import ai.antigem.data.agent.codex.CodexChatBackend
import ai.antigem.data.agent.codex.CodexPreferences
import ai.antigem.domain.model.Conversation
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.designsystem.*
import ai.antigem.ui.settings.SettingsSheet
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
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
        val statusSummary = when {
            actual != null -> listOfNotNull(
                actual.profileId?.let { res.getString(R.string.codex_preset_active, res.codexNativeProfileLabel(it)) },
                actual.approvalPolicy?.let { res.codexApprovalPolicyLabel(it) },
                actual.sandboxType?.let { res.codexSandboxTypeLabel(it) }
            ).joinToString(" · ").ifBlank { res.getString(R.string.codex_preset_applied) }
            selected != null -> res.getString(R.string.codex_preset_selected, res.codexNativeProfileLabel(selected))
            else -> res.getString(R.string.codex_preset_hint)
        }
        DsSectionHeader(
            title = res.getString(R.string.codex_preset_title),
            subtitle = statusSummary
        )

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
            CodexPermissionPicker(
                options = legacyModes.map { option ->
                    CodexPermissionChoice(option, codexModeLabel(option), codexModeDescription(option))
                },
                selectedKey = mode,
                enabled = !busy,
                onSelect = { option ->
                    if (option != mode) backend.setPermissionMode(option, expectedConversationId = active.id)
                }
            )
        } else if (allowedProfiles.isNotEmpty()) {
            val inheritKey = "__inherit__"
            val options = buildList {
                add(CodexPermissionChoice(inheritKey, res.getString(R.string.codex_preset_follow),
                    res.getString(R.string.codex_preset_follow_hint)))
                allowedProfiles.forEach { profile ->
                    val badge = when {
                        selected == profile.id && needsReview ->
                            res.getString(R.string.codex_preset_pending) to DsStatusTone.WARNING
                        selected == profile.id && actual?.profileId != profile.id ->
                            res.getString(R.string.composer_applies_on_send) to DsStatusTone.NEUTRAL
                        else -> null
                    }
                    add(CodexPermissionChoice(profile.id, res.codexNativeProfileLabel(profile.id),
                        res.codexNativeProfileDescription(profile.id, profile.description), badge))
                }
            }
            val selectedKey = when {
                mode == "inherit" -> inheritKey
                selected != null && allowedProfiles.any { it.id == selected } -> selected
                actual?.profileId != null && allowedProfiles.any { it.id == actual.profileId } -> actual.profileId!!
                else -> inheritKey
            }
            CodexPermissionPicker(options, selectedKey, enabled = !busy) { key ->
                if (!busy) {
                    if (key == inheritKey) {
                        if (mode != "inherit") backend.setPermissionMode("inherit", expectedConversationId = active.id)
                    } else {
                        val profile = allowedProfiles.firstOrNull { it.id == key }
                        if (profile != null && profile.allowed && (key != selectedKey || (selected == profile.id && needsReview))) {
                            pending = profile
                        }
                    }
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

private data class CodexPermissionChoice(
    val id: String, val label: String, val description: String,
    val badge: Pair<String, DsStatusTone>? = null
)

@Composable
private fun CodexPermissionPicker(
    options: List<CodexPermissionChoice>, selectedKey: String, enabled: Boolean,
    onSelect: (String) -> Unit
) {
    val title = LocalResources.current.getString(R.string.codex_preset_title)
    val chosen = options.firstOrNull { it.id == selectedKey }
    var showChoices by remember { mutableStateOf(false) }
    DsSettingsGroup(1) {
        DsSettingsRow(
            title = chosen?.label ?: title,
            subtitle = chosen?.description,
            enabled = enabled,
            showChevron = true,
            onClick = { showChoices = true },
            trailing = { chosen?.badge?.let { (label, tone) -> DsStatusPill(label = label, tone = tone) } }
        )
    }
    if (showChoices) {
        SettingsSheet(title = title, onDismiss = { showChoices = false }) {
            DsGroupedCard {
                Column(Modifier.fillMaxWidth().selectableGroup()) {
                    options.forEachIndexed { index, option ->
                        if (index > 0) DsHairlineDivider()
                        val current = option.id == selectedKey
                        DsSettingsRow(
                            modifier = Modifier.semantics {
                                role = Role.RadioButton
                                selected = current
                            },
                            title = option.label,
                            subtitle = option.description,
                            subtitleMaxLines = Int.MAX_VALUE,
                            enabled = enabled,
                            onClick = {
                                showChoices = false
                                onSelect(option.id)
                            },
                            trailing = { if (current) DsSelectionCheck() }
                        )
                    }
                }
            }
        }
    }
}
