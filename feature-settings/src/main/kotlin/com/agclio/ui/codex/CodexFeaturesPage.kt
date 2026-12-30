package com.agclio.ui.codex

import com.agclio.data.preferences.AppBuildConfig
import com.agclio.core.resources.R
import com.agclio.data.agent.codex.CodexSessionFacade
import com.agclio.data.agent.codex.CodexContextSettings
import com.agclio.data.agent.codex.readContextSettings
import com.agclio.data.agent.codex.writeContextSettings
import com.agclio.theme.AgclioDesign
import com.agclio.ui.designsystem.*
import com.agclio.ui.settings.AgentSettingsDetails
import com.agclio.ui.settings.SettingsContentCard
import com.agclio.ui.settings.SettingsPageBody
import com.agclio.ui.settings.SettingsSection
import com.agclio.ui.settings.rememberSettingsOperation
import android.content.res.Resources
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalResources
import kotlinx.coroutines.launch

private enum class CodexContextField { WINDOW, COMPACT }

@Composable
internal fun CodexFeaturesPage(backend: CodexSessionFacade, settingsTarget: String = backend.mcpSettingsTarget()) {
    val res = LocalResources.current
    val scope = rememberCoroutineScope()
    var failureDetail by remember { mutableStateOf<String?>(null) }
    var contextDetail by remember { mutableStateOf<String?>(null) }
    var features by remember { mutableStateOf<List<CodexSessionFacade.NativeFeature>?>(null) }
    var policy by remember { mutableStateOf<CodexSessionFacade.NativePolicy?>(null) }
    var contextSettings by remember { mutableStateOf<CodexContextSettings?>(null) }
    var contextWindowInput by remember { mutableStateOf("") }
    var autoCompactInput by remember { mutableStateOf("") }
    var editingContextField by remember { mutableStateOf<CodexContextField?>(null) }
    var contextMessage by remember { mutableStateOf<String?>(null) }
    var contextMessageTone by remember { mutableStateOf(DsStatusTone.SUCCESS) }
    val operation = rememberSettingsOperation(backend)
    val busy by operation.busy
    var notice by remember { mutableStateOf<String?>(null) }
    var noticeTone by remember { mutableStateOf(DsStatusTone.DANGER) }
    var pending by remember { mutableStateOf<CodexSessionFacade.NativeFeature?>(null) }
    fun showContextSettings(settings: CodexContextSettings) {
        contextSettings = settings
        contextWindowInput = settings.modelContextWindow?.toString().orEmpty()
        autoCompactInput = settings.autoCompactTokenLimit?.toString().orEmpty()
    }
    fun submitContextSettings(requested: CodexContextSettings, reset: Boolean) {
        scope.launch {
            operation.run {
                backend.writeContextSettings(
                    requested.modelContextWindow,
                    requested.autoCompactTokenLimit,
                    settingsTarget,
                ).onSuccess { saved ->
                    showContextSettings(saved)
                    contextDetail = null
                    val confirmed = saved == requested
                    contextMessageTone = if (confirmed) DsStatusTone.SUCCESS else DsStatusTone.WARNING
                    contextMessage = res.getString(when {
                        !confirmed -> R.string.codex_fx_context_not_applied
                        reset -> R.string.codex_fx_reset_ok
                        else -> R.string.codex_fx_save_ok
                    })
                }.onFailure { err ->
                    contextMessageTone = DsStatusTone.DANGER
                    contextDetail = err.message
                    contextMessage = res.getString(if (reset) R.string.codex_fx_reset_failed else R.string.codex_fx_save_failed)
                }
            }
        }
    }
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
            showContextSettings(loaded)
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

        val customLabel = res.getString(R.string.chat_palette_custom)
        val customSentinel = "__custom__"
        val windowOptions = windowPresets.map { (label, raw) -> DsSegmentOption(raw, label) } +
            DsSegmentOption(customSentinel, customLabel)
        val compactOptions = compactPresets.map { (label, raw) -> DsSegmentOption(raw, label) } +
            DsSegmentOption(customSentinel, customLabel)
        SettingsSection(
            title = res.getString(R.string.codex_fx_context),
            footer = res.getString(R.string.codex_fx_defaults)
        ) {
            DsSettingsGroup(count = 2) { idx ->
                if (idx == 0) {
                    DsOptionRow(
                        title = res.getString(R.string.codex_fx_limit),
                        options = windowOptions,
                        selected = if (windowPresets.any { it.second == contextWindowInput }) contextWindowInput else customSentinel,
                        selectedLabel = formatTokenPreset(contextWindowInput, windowPresets, defaultLabel),
                        enabled = !busy,
                        onSelect = { raw ->
                            if (raw == customSentinel) {
                                editingContextField = CodexContextField.WINDOW
                            } else {
                                contextWindowInput = raw
                                contextMessage = null
                            }
                        }
                    )
                } else {
                    DsOptionRow(
                        title = res.getString(R.string.codex_fx_compact),
                        options = compactOptions,
                        selected = if (compactPresets.any { it.second == autoCompactInput }) autoCompactInput else customSentinel,
                        selectedLabel = formatTokenPreset(autoCompactInput, compactPresets, defaultLabel),
                        enabled = !busy,
                        onSelect = { raw ->
                            if (raw == customSentinel) {
                                editingContextField = CodexContextField.COMPACT
                            } else {
                                autoCompactInput = raw
                                contextMessage = null
                            }
                        }
                    )
                }
            }
            contextMessage?.let { DsHintBanner(text = it, tone = contextMessageTone) }
            if (contextDirty || hasCustomContext) {
                DsActionPair(
                    secondaryLabel = res.getString(R.string.codex_fx_reset),
                    primaryLabel = res.getString(R.string.codex_fx_save),
                    secondaryEnabled = !busy && hasCustomContext,
                    primaryEnabled = !busy,
                    onSecondary = {
                        submitContextSettings(CodexContextSettings(), reset = true)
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
                        submitContextSettings(CodexContextSettings(windowVal, compactVal), reset = false)
                    },
                )
            }
        }

        AgentSettingsDetails(res.getString(R.string.codex_fx_help), DsRoundedIcons.Settings) {
            Text(res.getString(R.string.codex_fx_context_detail), style = AgclioDesign.typography.rowSubtitle)
            betaFeatures.forEach { feature ->
                Text(res.featureTitle(feature), style = AgclioDesign.typography.rowTitle)
                Text(res.featureHelp(feature), style = AgclioDesign.typography.rowSubtitle)
                if (AppBuildConfig.isDebug) Text("features.${feature.name}", style = AgclioDesign.typography.codeInline)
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
            if (AppBuildConfig.isDebug && diagnostics.any { it.isNotBlank() }) {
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
    editingContextField?.let { field ->
        val isWindow = field == CodexContextField.WINDOW
        val fieldLabel = res.getString(if (isWindow) R.string.codex_fx_limit else R.string.codex_fx_compact)
        val exampleText = res.getString(if (isWindow) R.string.codex_fx_example_context else R.string.codex_fx_example_compact)
        DsInputDialog(
            title = fieldLabel,
            initialValue = if (isWindow) contextWindowInput else autoCompactInput,
            confirmLabel = res.getString(android.R.string.ok),
            dismissLabel = res.getString(android.R.string.cancel),
            label = fieldLabel,
            showFieldLabel = false,
            placeholder = exampleText,
            supportingText = exampleText,
            unit = "tokens",
            digitsOnly = true,
            resetValue = "",
            resetLabel = res.getString(R.string.codex_fx_reset),
            singleLine = true,
            validator = { raw ->
                val trimmed = raw.trim()
                when {
                    trimmed.isEmpty() -> null
                    trimmed.toLongOrNull() == null ->
                        res.getString(R.string.codex_fx_limit_out_of_range, fieldLabel)
                    else -> null
                }
            },
            onDismiss = { editingContextField = null },
            onConfirm = { raw ->
                val cleaned = raw.trim()
                if (isWindow) contextWindowInput = cleaned else autoCompactInput = cleaned
                contextMessage = null
                editingContextField = null
            }
        )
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

private fun Resources.featureTitle(feature: CodexSessionFacade.NativeFeature): String =
    featureText(feature.name)?.let { getString(it.first) }
        ?: feature.title.ifBlank { feature.name }

private fun Resources.featureHelp(feature: CodexSessionFacade.NativeFeature): String =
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
