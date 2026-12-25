package ai.antigem.ui.settings

import ai.antigem.data.preferences.AppBuildConfig
import ai.antigem.core.resources.R
import androidx.compose.ui.platform.LocalConfiguration
import ai.antigem.data.local.LocalServerManager
import ai.antigem.data.local.LocalServerStatus
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.remote.RemoteServerManager
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppColors
import ai.antigem.theme.QuotaGreen
import ai.antigem.ui.components.AppToastHelper
import ai.antigem.ui.components.ChatToastType
import ai.antigem.ui.components.toDsStatusTone
import ai.antigem.ui.designsystem.DsActionPair
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsDangerRow
import ai.antigem.ui.designsystem.DsEmptyState
import ai.antigem.ui.designsystem.DsFormFieldRow
import ai.antigem.ui.designsystem.DsFormGroup
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsInsetDivider
import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSectionHeader
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsStatusPill
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsSwitch
import ai.antigem.ui.designsystem.DsTopBarExpandCard
import ai.antigem.ui.designsystem.LocalDsScrollToTop
import ai.antigem.ui.designsystem.dsStatusContentColor
import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

@Composable
internal fun PortForwardsCard(
    cardBg: Color,
    subtle: Color,
    reservedPorts: Set<Int>,
    editingIndex: Int?,
    onEditingIndexChange: (Int?) -> Unit
) {
    val context = LocalContext.current
    val prefs = remember(context) { AuthPreferences.getInstance(context) }
    var list by remember { mutableStateOf(prefs.getPortForwardsSync()) }
    var deleting by remember { mutableStateOf<Int?>(null) }
    var lastEditIndex by remember { mutableIntStateOf(-1) }
    var serverPort by remember { mutableStateOf("") }
    var localPort by remember { mutableStateOf("") }
    var name by remember { mutableStateOf("") }
    var serverError by remember { mutableStateOf<Int?>(null) }
    var localError by remember { mutableStateOf<Int?>(null) }
    val forwards by RemoteServerManager.localForwards.collectAsStateWithLifecycle()
    val ssh by RemoteServerManager.sshState.collectAsStateWithLifecycle()
    val live = AuthPreferences.currentRemoteMode
    val persistScope = rememberCoroutineScope()
    val scrollToTop = LocalDsScrollToTop.current

    fun persist(next: List<AuthPreferences.PortForward>) {
        list = next
        persistScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            prefs.savePortForwardsSync(next)
            RemoteServerManager.resyncTunnels()
        }
    }

    LaunchedEffect(editingIndex) {
        val idx = editingIndex ?: return@LaunchedEffect
        val wasOpen = lastEditIndex != idx && editingIndex != null
        lastEditIndex = idx
        val item = list.getOrNull(idx)
        serverPort = item?.serverPort?.toString().orEmpty()
        localPort = item?.localPort?.toString().orEmpty()
        name = item?.name.orEmpty()
        serverError = null
        localError = null
        if (wasOpen) scrollToTop?.invoke()
    }

    val formIndex = editingIndex ?: lastEditIndex

    DsTopBarExpandCard(
        expanded = editingIndex != null,
        title = stringResource(if (formIndex < 0) R.string.forward_add else R.string.forward_edit),
        label = "port_forward_expand_card"
    ) {
        DsFormGroup {
            DsFormFieldRow(
                label = stringResource(R.string.forward_name_optional),
                value = name,
                onValueChange = { name = it },
                maxLength = 40,
                imeAction = ImeAction.Next
            )
            DsFormFieldRow(
                label = stringResource(R.string.forward_server_port),
                value = serverPort,
                onValueChange = { serverPort = it; serverError = null; if (localPort.isBlank()) localError = null },
                supportingText = serverError?.let { stringResource(it) },
                isError = serverError != null,
                digitsOnly = true,
                maxLength = 5,
                imeAction = ImeAction.Next,
                required = true
            )
            DsFormFieldRow(
                label = stringResource(R.string.forward_phone_port),
                value = localPort,
                onValueChange = { localPort = it; localError = null },
                supportingText = stringResource(localError ?: R.string.forward_phone_port_hint),
                isError = localError != null,
                digitsOnly = true,
                maxLength = 5,
                imeAction = ImeAction.Done,
                showDivider = false
            )
        }
        list.getOrNull(formIndex)?.let { item ->
            DsHairlineDivider()
            DsSettingsRow(
                title = stringResource(R.string.forward_copy),
                icon = DsRoundedIcons.Copy,
                onClick = {
                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
                    val copied = try {
                        if (cm == null) false else {
                            cm.setPrimaryClip(android.content.ClipData.newPlainText(
                                context.getString(R.string.forward_clipboard_label), "http://127.0.0.1:${item.localPort}"
                            ))
                            true
                        }
                    } catch (_: RuntimeException) {
                        false
                    }
                    AppToastHelper.showToast(
                        context.getString(if (copied) R.string.forward_copied else R.string.forward_copy_failed),
                        if (copied) ChatToastType.SUCCESS else ChatToastType.ERROR
                    )
                }
            )
            DsSettingsRow(
                title = stringResource(R.string.forward_delete),
                destructive = true,
                onClick = {
                    onEditingIndexChange(null)
                    deleting = formIndex
                }
            )
        }
        DsActionPair(
            secondaryLabel = stringResource(R.string.accounts_ui_cancel),
            primaryLabel = stringResource(R.string.claude_providers_page_save),
            onSecondary = { onEditingIndexChange(null) },
            onPrimary = {
                val index = editingIndex ?: return@DsActionPair
                val sp = serverPort.trim().toIntOrNull()
                val lp = if (localPort.isBlank()) sp else localPort.trim().toIntOrNull()
                serverError = if (sp == null || sp !in 1..65535) R.string.forward_invalid_server else null
                localError = when {
                    localPort.isBlank() && serverError != null -> null
                    lp == null || lp !in 1024..65535 -> R.string.forward_invalid_local
                    lp in reservedPorts -> R.string.forward_reserved
                    list.withIndex().any { it.index != index && it.value.localPort == lp } -> R.string.forward_duplicate
                    else -> null
                }
                if (serverError == null && localError == null && sp != null && lp != null) {
                    val item = AuthPreferences.PortForward(sp, lp, name.trim(), list.getOrNull(index)?.enabled ?: true)
                    persist(if (index < 0) list + item else list.toMutableList().also { it[index] = item })
                    onEditingIndexChange(null)
                }
            }
        )
    }

    DsSectionHeader(stringResource(R.string.forward_rules, list.size))
    if (list.isEmpty()) DsEmptyState(icon = DsRoundedIcons.Server, title = stringResource(R.string.forward_empty))
    else DsSettingsGroup(list.size, containerColor = cardBg) { index ->
        val f = list[index]
        val status = forwards[f.localPort]?.takeIf { live && ssh.connected && it.serverPort == f.serverPort }
        val active = status?.opened == true
        val failed = status?.opened == false
        val state = stringResource(when {
            !f.enabled -> R.string.forward_disabled
            active -> R.string.forward_open
            failed -> R.string.forward_failed
            !live -> R.string.forward_apply_server
            !ssh.connected -> R.string.forward_wait_ssh
            else -> R.string.forward_opening
        })
        DsSettingsRow(title = f.name.ifBlank { stringResource(R.string.forward_port_name, f.serverPort) },
            subtitle = stringResource(R.string.forward_summary, f.serverPort, f.localPort, state),
            leading = { Box(Modifier.size(8.dp).clip(CircleShape).background(
                when { active && f.enabled -> QuotaGreen; failed && f.enabled -> AppColors.danger; f.enabled -> AppColors.warning; else -> subtle })) },
            trailing = { DsSwitch(checked = f.enabled, onCheckedChange = { on ->
                persist(list.toMutableList().also { it[index] = f.copy(enabled = on) })
            }) }, showChevron = true, onClick = { onEditingIndexChange(index) })
    }
    deleting?.let { index ->
        DsConfirmDialog(title = stringResource(R.string.forward_confirm_delete), confirmLabel = stringResource(R.string.browser_screen_delete),
            dismissLabel = stringResource(R.string.accounts_ui_cancel), destructive = true,
            onConfirm = { persist(list.filterIndexed { i, _ -> i != index }); deleting = null },
            onDismiss = { deleting = null })
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun RustHostControls() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val status by LocalServerManager.rustHostStatus.collectAsStateWithLifecycle()
    val connection = LocalServerManager.rustHostConnection()
    val lifecyclePolicy by ai.antigem.data.session.RustBridgeControlStore.lifecyclePolicy.collectAsStateWithLifecycle()
    val runtimeSlots by ai.antigem.data.session.RustBridgeControlStore.runtimeSlots.collectAsStateWithLifecycle()
    val preflight by ai.antigem.data.session.RustBridgeControlStore.preflight.collectAsStateWithLifecycle()
    val lastControlError by ai.antigem.data.session.RustBridgeControlStore.lastControlError.collectAsStateWithLifecycle()
    var updatingLifecycle by remember { mutableStateOf(false) }
    var version by remember(connection.generation, status) { mutableStateOf<String?>(null) }
    LaunchedEffect(connection.generation, status) {
        version = LocalServerManager.rustHostVersion(connection.generation)
        if (status is LocalServerStatus.Running) {
            ai.antigem.data.session.RustBridgeControlStore.refreshAll()
        }
    }
    LaunchedEffect(status) {
        if (status is LocalServerStatus.Stopped || status is LocalServerStatus.Idle) {
            LocalServerManager.startRustHost(context, restart = false)
        }
    }
    val label = when (status) {
        is LocalServerStatus.Running -> R.string.rust_host_running
        is LocalServerStatus.Starting -> R.string.rust_host_starting
        is LocalServerStatus.Stopping -> R.string.rust_host_stopping
        is LocalServerStatus.Error -> R.string.rust_host_failed
        else -> R.string.rust_host_stopped
    }
    val running = status is LocalServerStatus.Running
    val busy = status is LocalServerStatus.Starting || status is LocalServerStatus.Stopping
    val allSlots = remember(running, runtimeSlots) {
        if (!running) emptyList()
        else runtimeSlots.entries.sortedWith(compareByDescending<Map.Entry<String, ai.antigem.data.session.RuntimeSlotState>> { it.value.isWarm }.thenBy { it.key })
    }
    val envTools = remember(preflight) {
        preflight?.environment?.tools?.entries?.sortedBy { it.key }.orEmpty()
    }
    val envTag = preflight?.environment?.let { env ->
        listOf(env.os, env.arch).filter { it.isNotBlank() }.joinToString("/").ifBlank { null }
    }
    val hasDiagnostics = allSlots.isNotEmpty() || envTools.isNotEmpty() || version != null || (AppBuildConfig.isDebug && connection.baseUrl != null)
    var showDiagnostics by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }
    val runtimeModeUpdateFailed = stringResource(R.string.settings_runtime_mode_update_failed)
    DsGroupedCard {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = AgclioDesign.spacing.lg, vertical = AgclioDesign.spacing.md),
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
        ) {
            DsStatusPill(
                label = stringResource(label),
                tone = status.toDsStatusTone(),
                lifecycleDot = true
            )
            (status as? LocalServerStatus.Error)?.let {
                DsHintBanner(text = it.message, tone = DsStatusTone.DANGER)
            } ?: lastControlError?.takeIf { running && it.isNotBlank() }?.let { err ->
                DsHintBanner(text = err, tone = DsStatusTone.WARNING)
            }
        }
        if (running) {
            DsHairlineDivider()
            ai.antigem.ui.designsystem.DsOptionRow(
                title = stringResource(R.string.settings_runtime_mode_title),
                options = listOf(
                    ai.antigem.ui.designsystem.DsSegmentOption(
                        ai.antigem.data.session.RuntimeLifecycleMode.ON_DEMAND,
                        stringResource(R.string.settings_runtime_mode_on_demand),
                    ),
                    ai.antigem.ui.designsystem.DsSegmentOption(
                        ai.antigem.data.session.RuntimeLifecycleMode.KEEP_WARM,
                        stringResource(R.string.settings_runtime_mode_keep_warm),
                    ),
                ),
                selected = lifecyclePolicy.mode,
                enabled = !updatingLifecycle,
                onSelect = { targetMode ->
                    if (targetMode != lifecyclePolicy.mode) {
                        scope.launch {
                            updatingLifecycle = true
                            try {
                                ai.antigem.data.session.RustBridgeControlStore.updateLifecyclePolicy(mode = targetMode)
                                    .onFailure { err ->
                                        ai.antigem.ui.components.AppToastHelper.showToast(
                                            err.message ?: runtimeModeUpdateFailed,
                                            ai.antigem.ui.components.ChatToastType.ERROR,
                                        )
                                    }
                            } finally {
                                updatingLifecycle = false
                            }
                        }
                    }
                },
            )
        }
        if (hasDiagnostics) {
            DsHairlineDivider()
            ai.antigem.ui.designsystem.DsDisclosureHeader(
                title = stringResource(R.string.settings_advanced_diagnostics),
                summary = version,
                expanded = showDiagnostics,
                onToggle = { showDiagnostics = !showDiagnostics },
            )
            ai.antigem.ui.designsystem.DsExpandableContent(expanded = showDiagnostics) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(
                            start = AgclioDesign.spacing.lg,
                            end = AgclioDesign.spacing.lg,
                            bottom = AgclioDesign.spacing.md
                        ),
                    verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
                ) {
                    if (allSlots.isNotEmpty()) {
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
                            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
                        ) {
                            allSlots.forEach { (slotName, slot) ->
                                val pillLabel = when {
                                    slot.activeCount > 0 -> "$slotName · ${slot.activeCount}"
                                    !slot.isWarm && slot.state.isNotBlank() -> "$slotName · ${slot.state}"
                                    else -> slotName
                                }
                                DsStatusPill(
                                    label = pillLabel,
                                    tone = if (slot.isWarm) DsStatusTone.SUCCESS else DsStatusTone.NEUTRAL,
                                )
                            }
                        }
                    }
                    if (envTools.isNotEmpty()) {
                        val toolSummary = envTools.joinToString(", ") { (name, info) ->
                            if (info.installed) name else "$name (missing)"
                        }
                        Text(
                            text = stringResource(R.string.settings_runtime_cli_tools_label, toolSummary),
                            style = AgclioDesign.typography.rowSubtitle,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (AppBuildConfig.isDebug) {
                        connection.baseUrl?.let {
                            Text(it, style = AgclioDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                    version?.let { ver ->
                        val display = listOfNotNull(stringResource(R.string.rust_host_version_label, ver), envTag).joinToString(" · ")
                        Text(display, style = AgclioDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
        if (status is LocalServerStatus.Error) {
            DsHairlineDivider()
            DsSettingsRow(
                title = stringResource(R.string.codex_settings_screen_restart),
                icon = DsRoundedIcons.Refresh,
                showChevron = true,
                enabled = !busy,
                onClick = { LocalServerManager.startRustHost(context, restart = true) },
            )
        }
    }
}

@Composable
internal fun RemoteServerCard(cardBg: Color, subtle: Color, onShowLog: () -> Unit) {
    val context = LocalContext.current
    val status by LocalServerManager.status.collectAsStateWithLifecycle()
    val ssh by RemoteServerManager.sshState.collectAsStateWithLifecycle()
    val detail by RemoteServerManager.detail.collectAsStateWithLifecycle()
    val tunnels by RemoteServerManager.tunnels.collectAsStateWithLifecycle()

    val errorMessage = (status as? LocalServerStatus.Error)?.message
    val label = when (status) {
        is LocalServerStatus.Running -> stringResource(R.string.agclio_hub_controls_remote_running)
        is LocalServerStatus.Starting -> stringResource(R.string.agclio_hub_controls_remote_starting)
        is LocalServerStatus.Stopping -> stringResource(R.string.agclio_hub_controls_remote_stopping)
        is LocalServerStatus.Stopped -> stringResource(R.string.agclio_hub_controls_remote_stopped)
        is LocalServerStatus.Error -> stringResource(R.string.rust_host_failed)
        is LocalServerStatus.Idle -> stringResource(R.string.agclio_hub_controls_remote_idle)
    }
    val tone = status.toDsStatusTone()

    DsGroupedCard(containerColor = cardBg) {
        Column(Modifier.padding(AgclioDesign.spacing.lg), verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
            Text(stringResource(R.string.servers_settings_screen_server_control), style = AgclioDesign.typography.rowTitle)
            DsStatusPill(label = label, tone = tone, lifecycleDot = true)
            errorMessage?.takeIf { it.isNotBlank() }?.let {
                DsHintBanner(text = it, tone = DsStatusTone.DANGER)
            }
            if (AppBuildConfig.isDebug || status is LocalServerStatus.Error) {
                if (detail.isNotBlank() && detail != errorMessage) {
                    Text(detail, style = AgclioDesign.typography.rowSubtitle, color = subtle)
                }
                Text("SSH: " + ssh.message, style = AgclioDesign.typography.rowSubtitle,
                    color = if (ssh.connected) dsStatusContentColor(DsStatusTone.SUCCESS) else subtle)
                if (tunnels.isNotEmpty()) {
                    Text(stringResource(R.string.servers_settings_screen_ssh_tunnels), style = AgclioDesign.typography.rowSubtitle, color = subtle)
                    tunnels.forEach { Text("• $it", style = AgclioDesign.typography.codeInline, color = subtle) }
                }
            }
        }
        val running = status is LocalServerStatus.Running
        val busy = status is LocalServerStatus.Starting || status is LocalServerStatus.Stopping
        val showRecovery = status is LocalServerStatus.Error || (!running && !busy && !ssh.connected)
        val showLog = status is LocalServerStatus.Error || AppBuildConfig.isDebug
        if (showRecovery) {
            DsHairlineDivider()
            DsSettingsRow(
                title = stringResource(if (status is LocalServerStatus.Error) R.string.codex_settings_screen_restart else R.string.servers_settings_screen_start),
                icon = if (status is LocalServerStatus.Error) DsRoundedIcons.Refresh else DsRoundedIcons.Play,
                showChevron = true,
                enabled = !busy,
                onClick = {
                    if (status is LocalServerStatus.Error) LocalServerManager.restartServer(context)
                    else LocalServerManager.startServer(context, forceRestart = false)
                },
            )
        }
        if (showLog) {
            if (showRecovery) DsInsetDivider() else DsHairlineDivider()
            DsSettingsRow(
                title = stringResource(R.string.servers_settings_screen_server_log),
                icon = DsRoundedIcons.Terminal,
                showChevron = true,
                onClick = onShowLog,
            )
        }
    }
}
