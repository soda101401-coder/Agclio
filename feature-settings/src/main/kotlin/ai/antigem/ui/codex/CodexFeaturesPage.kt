package ai.antigem.ui.codex

import ai.antigem.core.resources.R
import ai.antigem.data.agent.codex.CodexChatBackend
import ai.antigem.data.agent.codex.CodexContextSettings
import ai.antigem.data.agent.codex.readContextSettings
import ai.antigem.data.agent.codex.writeContextSettings
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.designsystem.*
import ai.antigem.ui.settings.AgentSettingsDetails
import ai.antigem.ui.settings.SettingsContentCard
import ai.antigem.ui.settings.SettingsPageBody
import ai.antigem.ui.settings.SettingsSection
import ai.antigem.ui.settings.rememberSettingsOperation
import android.content.res.Resources
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun CodexFeaturesPage(backend: CodexChatBackend, settingsTarget: String = backend.mcpSettingsTarget()) {
    val res = LocalResources.current
    val scope = rememberCoroutineScope()
    var failureDetail by remember { mutableStateOf<String?>(null) }
    var contextDetail by remember { mutableStateOf<String?>(null) }
    var features by remember { mutableStateOf<List<CodexChatBackend.NativeFeature>?>(null) }
    var policy by remember { mutableStateOf<CodexChatBackend.NativePolicy?>(null) }
    var contextSettings by remember { mutableStateOf<CodexContextSettings?>(null) }
    var contextWindowInput by remember { mutableStateOf("") }
    var autoCompactInput by remember { mutableStateOf("") }
    var expandWindow by remember { mutableStateOf(false) }
    var expandCompact by remember { mutableStateOf(false) }
    var contextMessage by remember { mutableStateOf<String?>(null) }
    var contextMessageTone by remember { mutableStateOf(DsStatusTone.SUCCESS) }
    val operation = rememberSettingsOperation(backend)
    val busy by operation.busy
    var notice by remember { mutableStateOf<String?>(null) }
    var noticeTone by remember { mutableStateOf(DsStatusTone.DANGER) }
    var pending by remember { mutableStateOf<CodexChatBackend.NativeFeature?>(null) }
    suspend fun reload() = operation.run {
        failureDetail = null
        notice = null
        noticeTone = DsStatusTone.DANGER
        backend.nativeFeatures(settingsTarget = settingsTarget).onSuccess { features = it }.onFailure {
            features = null
            failureDetail = it.message
            notice = res.getString(R.string.codex_fx_read_failed)
        }
        backend.nativePolicy(settingsTarget = settingsTarget).onSuccess { policy = it }.onFailure {
            policy = null
            failureDetail = listOfNotNull(failureDetail, it.message).joinToString("\n")
            if (notice == null) notice = res.getString(R.string.codex_fx_policy_failed)
        }
        backend.readContextSettings(settingsTarget = settingsTarget).onSuccess { loaded ->
            contextSettings = loaded
            contextWindowInput = loaded.modelContextWindow?.toString().orEmpty()
            autoCompactInput = loaded.autoCompactTokenLimit?.toString().orEmpty()
        }.onFailure {
            contextDetail = it.message
            contextMessageTone = DsStatusTone.DANGER
            contextMessage = res.getString(R.string.codex_fx_context_failed)
        }
    }
    LaunchedEffect(backend) { reload() }

    val defaultLabel = res.getString(R.string.codex_fx_default)
    val windowPresets = listOf(defaultLabel to "", "200K" to "200000", "400K" to "400000", "1M" to "1000000")
    val compactPresets = listOf(defaultLabel to "", "150K" to "150000", "300K" to "300000", "800K" to "800000")
    val savedWindow = contextSettings?.modelContextWindow?.toString().orEmpty()
    val savedCompact = contextSettings?.autoCompactTokenLimit?.toString().orEmpty()
    val contextDirty = contextWindowInput != savedWindow || autoCompactInput != savedCompact
    val hasCustomContext = contextWindowInput.isNotEmpty() || autoCompactInput.isNotEmpty() ||
        contextSettings?.modelContextWindow != null || contextSettings?.autoCompactTokenLimit != null

    SettingsPageBody {
        val betaFeatures = features.orEmpty().filter { it.stage == "beta" }
        SettingsSection(
            title = res.getString(R.string.codex_fx_experiments),
            footer = if (betaFeatures.isNotEmpty()) res.getString(R.string.codex_fx_hint) else null
        ) {
            notice?.let { DsHintBanner(text = it, tone = noticeTone) }
            if (betaFeatures.isNotEmpty()) {
                DsSettingsGroup(count = betaFeatures.size) { idx ->
                    val feature = betaFeatures[idx]
                    val required = policy?.featureRequirements?.get(feature.name)
                    val defaultState = res.getString(if (feature.defaultEnabled) R.string.codex_fx_default_on else R.string.codex_fx_default_off)
                    val subtitle = if (required != null) res.getString(R.string.codex_fx_locked, defaultState) else defaultState
                    DsSettingsRow(
                        title = res.featureTitle(feature),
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
            } else if (!busy && features != null) {
                SettingsContentCard {
                    DsEmptyState(icon = DsRoundedIcons.Settings, title = res.getString(R.string.codex_fx_none), kind = DsEmptyStateKind.INLINE)
                }
            }
        }

        SettingsSection(
            title = res.getString(R.string.codex_fx_context),
            footer = res.getString(R.string.codex_fx_defaults)
        ) {
            DsSettingsGroup(count = 2) { idx ->
                if (idx == 0) {
                    DsExpandableSettingsRow(
                        title = res.getString(R.string.codex_fx_limit),
                        value = formatTokenPreset(contextWindowInput, windowPresets, defaultLabel),
                        expanded = expandWindow,
                        onToggle = { expandWindow = !expandWindow }
                    ) {
                        FlowRow(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            windowPresets.forEach { (label, raw) ->
                                DsPresetChip(
                                    label = label,
                                    selected = contextWindowInput == raw,
                                    enabled = !busy,
                                    onClick = { contextWindowInput = raw; contextMessage = null }
                                )
                            }
                        }
                        DsTextField(
                            value = contextWindowInput,
                            onValueChange = { contextWindowInput = it.filter(Char::isDigit); contextMessage = null },
                            label = res.getString(R.string.codex_fx_limit),
                            placeholder = res.getString(R.string.codex_fx_example_context),
                            singleLine = true,
                            enabled = !busy,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                } else {
                    DsExpandableSettingsRow(
                        title = res.getString(R.string.codex_fx_compact),
                        value = formatTokenPreset(autoCompactInput, compactPresets, defaultLabel),
                        expanded = expandCompact,
                        onToggle = { expandCompact = !expandCompact }
                    ) {
                        FlowRow(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            compactPresets.forEach { (label, raw) ->
                                DsPresetChip(
                                    label = label,
                                    selected = autoCompactInput == raw,
                                    enabled = !busy,
                                    onClick = { autoCompactInput = raw; contextMessage = null }
                                )
                            }
                        }
                        DsTextField(
                            value = autoCompactInput,
                            onValueChange = { autoCompactInput = it.filter(Char::isDigit); contextMessage = null },
                            label = res.getString(R.string.codex_fx_compact),
                            placeholder = res.getString(R.string.codex_fx_example_compact),
                            singleLine = true,
                            enabled = !busy,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }
            contextMessage?.let { DsHintBanner(text = it, tone = contextMessageTone) }
            if (expandWindow || expandCompact || contextDirty) {
                DsActionPair(
                    secondaryLabel = res.getString(R.string.codex_fx_reset),
                    primaryLabel = res.getString(R.string.codex_fx_save),
                    secondaryEnabled = !busy && hasCustomContext,
                    primaryEnabled = !busy,
                    onSecondary = {
                        scope.launch {
                            operation.run {
                                backend.writeContextSettings(null, null, settingsTarget)
                                    .onSuccess { saved ->
                                        contextSettings = saved
                                        contextWindowInput = ""
                                        autoCompactInput = ""
                                        contextDetail = null
                                        contextMessageTone = DsStatusTone.SUCCESS
                                        contextMessage = res.getString(R.string.codex_fx_reset_ok)
                                    }
                                    .onFailure { err ->
                                        contextMessageTone = DsStatusTone.DANGER
                                        contextDetail = err.message
                                        contextMessage = res.getString(R.string.codex_fx_reset_failed)
                                    }
                            }
                        }
                    },
                    onPrimary = save@{
                        val windowVal = contextWindowInput.trim().takeIf { it.isNotEmpty() }?.toLongOrNull()
                        val compactVal = autoCompactInput.trim().takeIf { it.isNotEmpty() }?.toLongOrNull()
                        val invalidField = when {
                            contextWindowInput.isNotBlank() && windowVal == null -> R.string.codex_fx_limit
                            autoCompactInput.isNotBlank() && compactVal == null -> R.string.codex_fx_compact
                            else -> null
                        }
                        if (invalidField != null) {
                            contextMessageTone = DsStatusTone.DANGER
                            contextMessage = res.getString(R.string.codex_fx_limit_out_of_range, res.getString(invalidField))
                            return@save
                        }
                        scope.launch {
                            operation.run {
                                backend.writeContextSettings(windowVal, compactVal, settingsTarget)
                                    .onSuccess { saved ->
                                        contextSettings = saved
                                        contextWindowInput = saved.modelContextWindow?.toString().orEmpty()
                                        autoCompactInput = saved.autoCompactTokenLimit?.toString().orEmpty()
                                        contextDetail = null
                                        contextMessageTone = DsStatusTone.SUCCESS
                                        contextMessage = res.getString(R.string.codex_fx_save_ok)
                                    }
                                    .onFailure { err ->
                                        contextMessageTone = DsStatusTone.DANGER
                                        contextDetail = err.message
                                        contextMessage = res.getString(R.string.codex_fx_save_failed)
                                    }
                            }
                        }
                    },
                )
            }
        }

        AgentSettingsDetails(res.getString(R.string.codex_fx_help), DsRoundedIcons.Settings) {
            Text(res.getString(R.string.codex_fx_context_detail), style = AgclioDesign.typography.rowSubtitle)
            betaFeatures.forEach { feature ->
                Text(res.featureTitle(feature), style = AgclioDesign.typography.rowTitle)
                Text(res.featureHelp(feature), style = AgclioDesign.typography.rowSubtitle)
                Text("features.${feature.name}", style = AgclioDesign.typography.codeInline)
            }
            Text(res.getString(R.string.codex_fx_policy), style = AgclioDesign.typography.rowTitle)
            policy?.let { snapshot ->
                snapshot.restrictions.forEach { (key, value) ->
                    Text(res.policyTitle(key), style = AgclioDesign.typography.rowTitle)
                    Text(res.policyValue(key, value), style = AgclioDesign.typography.rowSubtitle)
                }
                snapshot.profiles?.forEach { profile ->
                    val state = if (profile.allowed) R.string.codex_fx_available else R.string.codex_fx_restricted
                    Text(res.codexNativeProfileLabel(profile.id) + " · " + res.getString(state), style = AgclioDesign.typography.rowTitle)
                    Text(res.codexNativeProfileDescription(profile.id, profile.description), style = AgclioDesign.typography.rowSubtitle)
                }
                if (snapshot.restrictions.isEmpty() && snapshot.profiles?.isEmpty() == true && snapshot.diagnostics.isEmpty()) {
                    Text(res.getString(R.string.codex_fx_no_policy), style = AgclioDesign.typography.rowSubtitle)
                }
            }
            val diagnostics = listOfNotNull(contextDetail, failureDetail) + policy?.diagnostics.orEmpty()
            if (diagnostics.any { it.isNotBlank() }) {
                Text(res.getString(R.string.cli_panel_details), style = AgclioDesign.typography.rowTitle)
                DsTextLogPanel(text = diagnostics.joinToString("\n"))
            }
        }
    }
    pending?.let { feature ->
        DsConfirmDialog(title = res.featureTitle(feature), message = res.featureHelp(feature) + "\n\n" + res.getString(R.string.codex_fx_confirm),
            confirmLabel = if (feature.enabled) res.getString(R.string.codex_fx_disable) else res.getString(R.string.codex_fx_enable), dismissLabel = res.getString(android.R.string.cancel),
            confirmEnabled = !busy, onDismiss = { pending = null }, onConfirm = {
                pending = null
                scope.launch {
                    operation.run {
                        failureDetail = null
                        notice = null
                        noticeTone = DsStatusTone.DANGER
                        backend.setNativeFeature(feature.name, !feature.enabled, settingsTarget).onSuccess {
                            features = it.features
                            if (it.overridden) {
                                noticeTone = DsStatusTone.WARNING
                                notice = res.getString(R.string.codex_fx_overridden)
                            }
                        }.onFailure {
                            failureDetail = it.message
                            notice = res.getString(R.string.codex_fx_apply_failed)
                            features = null
                        }
                    }
                }
            })
    }
}

private fun formatTokenPreset(value: String, presets: List<Pair<String, String>>, defaultLabel: String): String {
    if (value.isBlank()) return defaultLabel
    presets.firstOrNull { it.second == value }?.let { return it.first }
    val num = value.toLongOrNull() ?: return value
    return when {
        num >= 1_000_000L && num % 1_000_000L == 0L -> "${num / 1_000_000L}M"
        num >= 1_000L && num % 1_000L == 0L -> "${num / 1_000L}K"
        else -> value
    }
}

// Match stable keys only. The CLI remains authoritative for availability, policy and state.
private fun featureText(name: String): Pair<Int, Int>? = when (name) {
    "analytics_plan_history" -> R.string.codex_fx_title_analytics_plan_history to R.string.codex_fx_help_analytics_plan_history
    "login_shell_package_path" -> R.string.codex_fx_title_login_shell_package_path to R.string.codex_fx_help_login_shell_package_path
    "network_proxy" -> R.string.codex_fx_title_network_proxy to R.string.codex_fx_help_network_proxy
    "respect_system_proxy" -> R.string.codex_fx_title_respect_system_proxy to R.string.codex_fx_help_respect_system_proxy
    "prevent_idle_sleep" -> R.string.codex_fx_title_prevent_idle_sleep to R.string.codex_fx_help_prevent_idle_sleep
    "terminal_resize_reflow" -> R.string.codex_fx_title_terminal_resize_reflow to R.string.codex_fx_help_terminal_resize_reflow
    "memories" -> R.string.codex_fx_title_memories to R.string.codex_fx_help_memories
    "external_migration" -> R.string.codex_fx_title_external_migration to R.string.codex_fx_help_external_migration
    "goals" -> R.string.codex_fx_title_goals to R.string.codex_fx_help_goals
    "daemon_auto_start" -> R.string.codex_fx_title_daemon_auto_start to R.string.codex_fx_help_daemon_auto_start
    "fast_mode" -> R.string.codex_fx_title_fast_mode to R.string.codex_fx_help_fast_mode
    "ultrafast_mode" -> R.string.codex_fx_title_ultrafast_mode to R.string.codex_fx_help_ultrafast_mode
    "multi_agent" -> R.string.codex_fx_title_multi_agent to R.string.codex_fx_help_multi_agent
    "apps" -> R.string.codex_fx_title_apps to R.string.codex_fx_help_apps
    "shell_snapshot" -> R.string.codex_fx_title_shell_snapshot to R.string.codex_fx_help_shell_snapshot
    "unified_exec" -> R.string.codex_fx_title_unified_exec to R.string.codex_fx_help_unified_exec
    "hooks" -> R.string.codex_fx_title_hooks to R.string.codex_fx_help_hooks
    "plugins" -> R.string.codex_fx_title_plugins to R.string.codex_fx_help_plugins
    else -> null
}

private fun Resources.featureTitle(feature: CodexChatBackend.NativeFeature): String =
    featureText(feature.name)?.let { getString(it.first) }
        ?: feature.title.ifBlank { feature.name }

private fun Resources.featureHelp(feature: CodexChatBackend.NativeFeature): String =
    featureText(feature.name)?.let { getString(it.second) }
        ?: listOf(getString(R.string.codex_fx_unknown), feature.description)
            .filter { it.isNotBlank() }.joinToString("\n")

private fun Resources.policyTitle(key: String): String = when (key) {
    "allowedApprovalPolicies" -> getString(R.string.codex_fx_policy_allowed_approval_policies)
    "allowedSandboxModes" -> getString(R.string.codex_fx_policy_allowed_sandbox_modes)
    "allowedPermissionProfiles" -> getString(R.string.codex_fx_policy_allowed_permission_profiles)
    "defaultPermissions" -> getString(R.string.codex_fx_policy_default_permissions)
    "allowManagedHooksOnly" -> getString(R.string.codex_fx_policy_allow_managed_hooks_only)
    "allowRemoteControl" -> getString(R.string.codex_fx_policy_allow_remote_control)
    "allowLoginShell" -> getString(R.string.codex_fx_policy_allow_login_shell)
    "allowedWebSearchModes" -> getString(R.string.codex_fx_policy_allowed_web_search_modes)
    "allowBrowserAndComputerUse" -> getString(R.string.codex_fx_policy_allow_browser_and_computer_use)
    else -> key
}

private fun Resources.policyValue(key: String, raw: String): String {
    fun translated(value: String) = when (key) {
        "allowedApprovalPolicies" -> codexApprovalPolicyLabel(value)
        "allowedSandboxModes" -> codexSandboxTypeLabel(value)
        "allowedPermissionProfiles", "defaultPermissions" -> codexNativeProfileLabel(value)
        "allowedWebSearchModes" -> when (value) {
            "disabled" -> getString(R.string.codex_fx_disable)
            "cached" -> getString(R.string.codex_fx_cached)
            "live" -> getString(R.string.codex_fx_live)
            else -> value
        }
        else -> value
    }
    return when (raw) {
        "true" -> getString(R.string.codex_fx_yes)
        "false" -> getString(R.string.codex_fx_no)
        else -> if (raw.startsWith("[")) {
            val entries = runCatching { org.json.JSONArray(raw) }.getOrNull() ?: return raw
            if (entries.length() == 0) getString(R.string.codex_fx_no_entries)
            else (0 until entries.length()).joinToString(" · ") { translated(entries.optString(it)) }
        } else translated(raw.removeSurrounding("\""))
    }
}
