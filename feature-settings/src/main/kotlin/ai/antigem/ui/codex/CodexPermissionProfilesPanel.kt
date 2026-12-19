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
            ai.antigem.ui.settings.AgentModeSetting(
                legacyModes,
                mode,
                { codexModeLabel(it) },
                { codexModeDescription(it) },
                { backend.setPermissionMode(it, expectedConversationId = active.id) }
            )
        } else if (allowedProfiles.isNotEmpty()) {
            val inheritKey = "__inherit__"
            val options = buildList {
                add(DsSegmentOption(inheritKey, res.getString(R.string.codex_preset_follow), enabled = !busy))
                allowedProfiles.forEach { profile ->
                    add(
                        DsSegmentOption(
                            value = profile.id,
                            label = res.codexNativeProfileLabel(profile.id),
                            enabled = !busy && profile.allowed
                        )
                    )
                }
            }
            val selectedKey = when {
                mode == "inherit" -> inheritKey
                selected != null && allowedProfiles.any { it.id == selected } -> selected
                actual?.profileId != null && allowedProfiles.any { it.id == actual.profileId } -> actual.profileId!!
                else -> inheritKey
            }
            val handleSelect: (String) -> Unit = { key ->
                if (!busy) {
                    if (key == inheritKey) {
                        if (mode != "inherit") {
                            backend.setPermissionMode("inherit", expectedConversationId = active.id)
                        }
                    } else {
                        val profile = allowedProfiles.firstOrNull { it.id == key }
                        if (profile != null && profile.allowed && (key != selectedKey || (selected == profile.id && needsReview))) {
                            pending = profile
                        }
                    }
                }
            }
            val activeProfile = allowedProfiles.firstOrNull { it.id == selectedKey }
            val activeDesc = if (activeProfile == null) {
                res.getString(R.string.codex_preset_follow_hint)
            } else {
                res.codexNativeProfileDescription(activeProfile.id, activeProfile.description)
            }
            val statusBadge: Pair<String, DsStatusTone>? = activeProfile?.let { profile ->
                val isActual = actual?.profileId == profile.id
                when {
                    selected == profile.id && needsReview -> res.getString(R.string.codex_preset_pending) to DsStatusTone.WARNING
                    selected == profile.id && !needsReview && !isActual -> res.getString(R.string.composer_applies_on_send) to DsStatusTone.NEUTRAL
                    else -> null
                }
            }
            val descContent: @Composable (Modifier) -> Unit = { descModifier ->
                DsMorphingContent(
                    targetState = Triple(selectedKey, activeDesc, statusBadge),
                    modifier = descModifier,
                    direction = { from, to ->
                        options.indexOfFirst { it.value == to.first }
                            .compareTo(options.indexOfFirst { it.value == from.first })
                    },
                    contentKey = { it.first to it.third?.first },
                    label = "codex_native_profile_desc"
                ) { (_, desc, badge) ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.Top,
                        horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
                    ) {
                        Text(
                            text = desc,
                            style = AgclioDesign.typography.rowSubtitle,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.weight(1f)
                        )
                        badge?.let { (label, tone) ->
                            DsStatusPill(label = label, tone = tone)
                        }
                    }
                }
            }

            if (options.size <= 4) {
                ai.antigem.ui.settings.SettingsContentCard {
                    DsAdaptiveSlidingSelector(
                        options = options,
                        selected = selectedKey,
                        enabled = !busy,
                        onSelect = handleSelect
                    )
                    descContent(Modifier.fillMaxWidth())
                }
            } else {
                DsGroupedCard {
                    Column(modifier = Modifier.fillMaxWidth()) {
                        DsAnchoredChoiceRow(
                            title = res.getString(R.string.codex_preset_title),
                            options = options,
                            selected = selectedKey,
                            onSelect = handleSelect
                        )
                        descContent(
                            Modifier
                                .fillMaxWidth()
                                .padding(
                                    start = AgclioDesign.spacing.lg,
                                    end = AgclioDesign.spacing.lg,
                                    bottom = AgclioDesign.spacing.md
                                )
                        )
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
