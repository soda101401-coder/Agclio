package ai.antigem.ui.settings

import ai.antigem.core.resources.R
import ai.antigem.data.agent.AgentControlScope
import ai.antigem.data.agent.paseo.PaseoAuthMode
import ai.antigem.data.agent.paseo.PaseoV2Controller
import ai.antigem.data.agent.paseo.PaseoConnectionMode
import ai.antigem.data.agent.paseo.PaseoOptionControl
import ai.antigem.data.agent.paseo.PaseoSelectionState
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.components.AgentCapabilitySettings
import ai.antigem.ui.designsystem.DsAnchoredChoiceMenu
import ai.antigem.ui.designsystem.DsAnchoredChoiceRow
import ai.antigem.ui.designsystem.DsChoiceMenuOption
import ai.antigem.ui.designsystem.DsExpandableContent
import ai.antigem.ui.designsystem.DsFormFieldRow
import ai.antigem.ui.designsystem.DsFormGroup
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.ui.designsystem.DsMorphingContent
import ai.antigem.ui.designsystem.DsOptionRow
import ai.antigem.ui.designsystem.DsPasswordFormFieldRow
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSectionHeader
import ai.antigem.ui.designsystem.DsSegmentOption
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsSwitch
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import java.net.URI
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.launch

/**
 * Version choices for the local Paseo service: few short labels, so it uses the shared
 * short-option menu instead of a page-sized picker.
 */
@Composable
internal fun PaseoVersionMenu(
    expanded: Boolean,
    current: String?,
    runtimeId: String?,
    compatible: String,
    installReady: Boolean,
    backend: PaseoV2Controller,
    onDismiss: () -> Unit,
) {
    var attempts by remember { mutableStateOf(0) }
    val choices by produceState<Result<List<String>>?>(null, backend, attempts) {
        value = null
        value = runCatching { backend.localServiceVersions() }
    }
    var installed by remember(backend, runtimeId) { mutableStateOf(emptyList<String>()) }
    LaunchedEffect(backend, runtimeId, expanded, attempts) {
        if (expanded) {
            installed = runCatching { backend.installedLocalServiceVersions() }.getOrElse { failure ->
                if (failure is CancellationException) throw failure
                emptyList()
            }
        }
    }
    val result = choices
    val releases = remember(result, installed, compatible) {
        (result?.getOrNull().orEmpty() + installed + compatible).distinct()
    }
    DsAnchoredChoiceMenu(
        expanded = expanded,
        options = releases.map { release ->
            DsChoiceMenuOption(
                id = release,
                label = release,
                subtitle = if (release in installed) stringResource(R.string.shared_tools_online_installed) else null,
                enabled = installReady,
            )
        },
        selectedId = current,
        onSelect = { release -> backend.installLocalService(release) },
        onDismissRequest = onDismiss,
        loading = result == null,
        loadingLabel = stringResource(R.string.shared_tools_loading),
        errorText = result?.exceptionOrNull()?.message,
        retryLabel = stringResource(R.string.shared_tools_retry),
        onRetry = { attempts++ },
    )
}

@Composable
internal fun PaseoLocalConnectionEditor(
    mode: PaseoConnectionMode,
    endpoint: String,
    auth: PaseoAuthMode,
    dataDirectory: String,
    password: String,
    localSaveError: String?,
    onModeChange: (PaseoConnectionMode) -> Unit,
    onEndpointChange: (String) -> Unit,
    onAuthChange: (PaseoAuthMode) -> Unit,
    onDataDirectoryChange: (String) -> Unit,
    onPasswordChange: (String) -> Unit,
    onBack: () -> Unit,
    onSave: () -> Unit,
) {
    SettingsEditor(
        title = stringResource(R.string.agclio_paseo_edit_connection),
        onBack = onBack,
        canSave = mode == PaseoConnectionMode.AUTO || endpoint.isNotBlank(),
        onSave = onSave,
    ) {
        DsGroupedCard {
            DsOptionRow(
                title = stringResource(R.string.agclio_paseo_connection_mode),
                options = listOf(
                    DsSegmentOption(PaseoConnectionMode.AUTO, stringResource(R.string.agclio_paseo_auto)),
                    DsSegmentOption(PaseoConnectionMode.MANUAL, stringResource(R.string.agclio_paseo_manual)),
                ),
                selected = mode,
                onSelect = onModeChange,
            )
        }
        DsExpandableContent(expanded = mode == PaseoConnectionMode.MANUAL) {
            DsFormGroup {
                DsFormFieldRow(
                    label = stringResource(R.string.agclio_paseo_endpoint),
                    value = endpoint,
                    onValueChange = onEndpointChange,
                    placeholder = "http://127.0.0.1:8787",
                    isUrl = true,
                    showDivider = false,
                    imeAction = ImeAction.Done,
                )
            }
        }
        DsGroupedCard {
            DsOptionRow(
                title = stringResource(R.string.agclio_paseo_auth_mode),
                options = listOf(
                    DsSegmentOption(PaseoAuthMode.LOCAL_CREDENTIAL, stringResource(R.string.agclio_paseo_local_credential)),
                    DsSegmentOption(PaseoAuthMode.PASSWORD, stringResource(R.string.agclio_paseo_password)),
                    DsSegmentOption(PaseoAuthMode.NONE, stringResource(R.string.agclio_paseo_no_auth)),
                ),
                selected = auth,
                onSelect = onAuthChange,
            )
        }
        val authOrder = listOf(PaseoAuthMode.LOCAL_CREDENTIAL, PaseoAuthMode.PASSWORD, PaseoAuthMode.NONE)
        DsMorphingContent(
            targetState = auth,
            modifier = Modifier.fillMaxWidth(),
            direction = { from, to -> authOrder.indexOf(to).compareTo(authOrder.indexOf(from)) },
            label = "paseo_auth_mode_fields",
        ) { selectedAuth ->
            when (selectedAuth) {
                PaseoAuthMode.PASSWORD -> DsFormGroup {
                    DsPasswordFormFieldRow(
                        label = stringResource(R.string.agclio_paseo_daemon_password),
                        value = password,
                        onValueChange = onPasswordChange,
                        showDescription = stringResource(R.string.agclio_paseo_show_password),
                        hideDescription = stringResource(R.string.agclio_paseo_hide_password),
                        showDivider = false,
                        imeAction = ImeAction.Done,
                    )
                }
                PaseoAuthMode.LOCAL_CREDENTIAL -> DsFormGroup {
                    DsFormFieldRow(
                        label = stringResource(R.string.agclio_paseo_data_directory),
                        value = dataDirectory,
                        onValueChange = onDataDirectoryChange,
                        placeholder = stringResource(R.string.agclio_paseo_ui_data_dir_example),
                        showDivider = false,
                        imeAction = ImeAction.Done,
                    )
                }
                PaseoAuthMode.NONE -> {}
            }
        }
        localSaveError?.let { DsHintBanner(text = it, tone = DsStatusTone.DANGER) }
    }
}

@Composable
internal fun PaseoGuideDialog(onDismiss: () -> Unit) {
    FeatureGuideDialog(title = stringResource(R.string.agclio_paseo_guide), onDismiss = onDismiss) {
        DsGroupedCard {
            Column(Modifier.padding(SettingsDesign.PageGutter), verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
                DsSectionHeader(stringResource(R.string.agclio_paseo_guide_connection))
                Hint(stringResource(R.string.agclio_paseo_guide_auto))
                Hint(stringResource(R.string.agclio_paseo_guide_manual))
                Hint(stringResource(R.string.agclio_paseo_guide_test))
            }
        }
        DsGroupedCard {
            Column(Modifier.padding(SettingsDesign.PageGutter), verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
                DsSectionHeader(stringResource(R.string.agclio_paseo_guide_startup))
                Hint(stringResource(R.string.agclio_paseo_guide_demand))
                Hint(stringResource(R.string.agclio_paseo_guide_managed))
            }
        }
        DsGroupedCard {
            Column(Modifier.padding(SettingsDesign.PageGutter), verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
                DsSectionHeader(stringResource(R.string.agclio_paseo_guide_tools))
                Hint(stringResource(R.string.agclio_paseo_guide_tools_desc))
            }
        }
    }
}

@Composable
internal fun PaseoToolsSetting(backend: PaseoV2Controller, connected: Boolean) {
    var enabled by remember { mutableStateOf<Boolean?>(null) }
    var busy by remember { mutableStateOf(false) }
    var failure by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()

    val timeoutMessage = stringResource(R.string.agclio_paseo_tools_timeout)
    val errorMessage = stringResource(R.string.agclio_paseo_tools_error)

    suspend fun load(next: Boolean? = null) {
        busy = true
        failure = null
        try {
            enabled = backend.orchestrationEnabled(next)
        } catch (_: TimeoutCancellationException) {
            failure = timeoutMessage
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            failure = error.message ?: errorMessage
        } finally {
            busy = false
        }
    }

    LaunchedEffect(connected) {
        enabled = null
        if (connected) load()
    }
    DsSettingsGroup(1) {
        DsSettingsRow(
            title = stringResource(R.string.agclio_paseo_inject_tools),
            subtitle = if (!connected) stringResource(R.string.agclio_paseo_connect_first) else if (busy) stringResource(R.string.agclio_paseo_tools_busy) else if (enabled == null) stringResource(R.string.agclio_paseo_tools_unknown) else stringResource(R.string.agclio_paseo_tools_description),
            trailing = {
                DsSwitch(
                    checked = enabled == true,
                    enabled = connected && enabled != null && !busy,
                    onCheckedChange = { next -> scope.launch { load(next) } },
                )
            },
        )
    }
    failure?.let {
        DsHintBanner(
            text = it,
            icon = DsRoundedIcons.Error,
            tone = DsStatusTone.DANGER,
            actionLabel = if (connected && !busy) stringResource(R.string.agclio_paseo_retry_read) else null,
            onAction = if (connected && !busy) { { scope.launch { load() } } } else null,
        )
    }
}

internal fun isValidWsEndpoint(endpoint: String): Boolean {
    val uri = runCatching { URI(endpoint.trim()) }.getOrNull() ?: return false
    return uri.scheme in setOf("ws", "wss") && !uri.host.isNullOrBlank()
}

/** The daemon supplies both the control definitions and their effective values. */
@Composable
internal fun PaseoNativeProviderOptions(
    backend: PaseoV2Controller,
    provider: String,
    model: String?,
    cwd: String,
    selection: PaseoSelectionState,
    endpoint: String?,
) {
    val result by produceState<Result<List<PaseoOptionControl>>?>(null, backend, provider, model, cwd, selection, endpoint) {
        value = null
        value = try {
            Result.success(backend.readDefaultProviderControls(provider, model, cwd))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            Result.failure(failure)
        }
    }
    Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xxs)) {
        DsSectionHeader(stringResource(R.string.agent_control_provider_options))
        if (cwd.isNotBlank()) {
            Text(
                text = cwd,
                style = AgclioDesign.typography.rowSubtitle,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 4.dp),
            )
        }
    }
    val response = result?.getOrNull()
    if (result == null) {
        DsLoadingRow(stringResource(R.string.agclio_paseo_ui_loading_options))
        return
    }
    result?.exceptionOrNull()?.let {
        DsHintBanner(text = it.message ?: stringResource(R.string.agent_control_provider_options_failed), tone = DsStatusTone.WARNING)
    }
    if (response != null && response.isEmpty()) {
        Text(stringResource(R.string.agent_control_provider_options_empty), style = AgclioDesign.typography.rowSubtitle)
    }
    if (!response.isNullOrEmpty()) {
        val nativeById = response.associateBy { it.key }
        AgentCapabilitySettings(
            controls = response.mapNotNull { it.toAgentControl(AgentControlScope.GLOBAL) },
            onSelect = { id, choice ->
                nativeById[id]?.nativeChoiceValue(choice)?.let { value ->
                    backend.setDefaultProviderOption(provider, model, id, value)
                }
            },
        )
    }
}

@Composable
internal fun PaseoChoice(label: String, values: List<String>, selected: String, onSelected: (String) -> Unit) {
    val options = remember(values) { values.map { DsSegmentOption(value = it, label = it) } }
    DsAnchoredChoiceRow(
        title = label,
        options = options,
        selected = selected,
        onSelect = onSelected,
    )
}
