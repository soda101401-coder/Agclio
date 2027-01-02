package com.agclio.ui.settings

import com.agclio.data.preferences.AppBuildConfig
import com.agclio.core.resources.R
import com.agclio.data.local.*
import com.agclio.theme.AgclioDesign
import com.agclio.ui.components.toVisualStatus
import com.agclio.ui.designsystem.DsChoiceRow
import com.agclio.ui.designsystem.DsSectionFooter
import com.agclio.ui.designsystem.DsConnectionNotice
import com.agclio.ui.designsystem.DsConfirmDialog
import com.agclio.ui.designsystem.DsMorphingContent
import com.agclio.ui.designsystem.DsTopBarIconButton
import com.agclio.ui.designsystem.DsLoadingRow
import com.agclio.ui.designsystem.DsAnchoredChoiceRow
import com.agclio.ui.designsystem.DsSegmentOption
import com.agclio.ui.designsystem.DsSectionHeader
import com.agclio.ui.designsystem.DsHintBanner
import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.ui.designsystem.DsSettingsGroup
import com.agclio.ui.designsystem.DsSettingsRow
import com.agclio.ui.designsystem.DsStatusTone
import com.agclio.ui.designsystem.DsLogPanel
import com.agclio.ui.designsystem.DsTextField
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.selection.selectableGroup

private data class BackgroundTarget(val distro: LinuxTerminalRuntime?, val policy: LinuxExecPolicy) {
    val title: String get() = distro?.let { it.title + " · " + when (policy) {
        LinuxExecPolicy.AGCLIO_RT -> "Agclio-RT"
        LinuxExecPolicy.BURROW -> "Burrow"
        LinuxExecPolicy.ROOT -> "Root"
        LinuxExecPolicy.DEFAULT -> "Crest"
    } } ?: "Android Native"
}

private fun RuntimeHostPhase.runtimeHostStatusRes(connected: Boolean): Int =
    (if (!connected && active) RuntimeHostPhase.UNKNOWN else this).toVisualStatus().labelRes

@Composable
internal fun RuntimeHostSettings(cardBg: Color) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val snapshot by RuntimeHostClient.snapshot.collectAsStateWithLifecycle()
    val connected by RuntimeHostClient.connected.collectAsStateWithLifecycle()
    val pageOperation = rememberSettingsOperation()
    val busy by pageOperation.busy
    var initialConnecting by remember { mutableStateOf(true) }
    var reconnecting by remember { mutableStateOf(false) }
    var showGuide by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var target by remember { mutableStateOf<BackgroundTarget?>(null) }
    var command by remember { mutableStateOf("") }
    var requested by remember { mutableStateOf<String?>(null) }
    var stoppingAll by remember { mutableStateOf<String?>(null) }
    var stoppingSession by remember { mutableStateOf<RuntimeHostSession?>(null) }
    var detailId by remember { mutableStateOf<String?>(null) }
    var showDiagnostics by rememberSaveable { mutableStateOf(false) }
    var localExecutions by remember { mutableStateOf<List<RuntimeExecutionStatus>>(emptyList()) }
    val app = context.applicationContext
    val rustHostStatus by LocalServerManager.rustHostStatus.collectAsStateWithLifecycle()
    val hostGeneration = remember(rustHostStatus) { LocalServerManager.rustHostConnection().generation }
    val hubStatus by LocalServerManager.agyHubPreviewStatus.collectAsStateWithLifecycle()
    val lifecycleOwner = LocalLifecycleOwner.current
    var nativeInventory by remember(hostGeneration) { mutableStateOf<NativeServiceInventory?>(null) }
    LaunchedEffect(lifecycleOwner, hostGeneration) {
        if (hostGeneration == null) return@LaunchedEffect
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                val observed = LocalServerManager.nativeServiceInventory()
                val nextInventory = observed.takeIf { it.hostGeneration == hostGeneration }
                if (nextInventory != nativeInventory) nativeInventory = nextInventory
                delay(5000)
            }
        }
    }

    fun control(fallbackRes: Int, connecting: Boolean = false, block: () -> Unit) {
        pageOperation.launch(scope, onStart = {
            error = null
            reconnecting = connecting
        }) {
            try { withContext(Dispatchers.IO) { block() } }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) { error = failure.message?.takeIf { it.isNotBlank() } ?: context.getString(fallbackRes) }
            finally { reconnecting = false }
        }
    }
    LaunchedEffect(app) {
        try { withContext(Dispatchers.IO) { RuntimeHostClient.connect(app) } }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: Exception) { error = failure.message?.takeIf { it.isNotBlank() } ?: context.getString(R.string.runtime_host_connect_error) }
        finally { initialConnecting = false }
    }
    LaunchedEffect(lifecycleOwner, app) {
        // Observe the existing in-process registry only while this page is active in the foreground.
        // Never open protocol streams or probe a CLI merely to render a list.
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                val nextExecutions = withContext(Dispatchers.IO) { RuntimeExecutions.snapshot() }
                if (nextExecutions != localExecutions) localExecutions = nextExecutions
                delay(1000)
            }
        }
    }
    val unknownLabel = stringResource(R.string.runtime_host_request_unknown)
    LaunchedEffect(requested, snapshot?.sessions?.any { it.requestId == requested }) {
        val id = requested ?: return@LaunchedEffect
        if (snapshot?.sessions?.any { it.requestId == id } == true) {
            requested = null
        } else {
            delay(10000)
            if (requested == id) {
                val result = withContext(Dispatchers.IO) { runCatching { RuntimeHostClient.inspect(app, id) }.getOrNull() }
                if (result == null) error = unknownLabel + " · " + id
                requested = null
            }
        }
    }

    val status = snapshot
    val connectionBusy = initialConnecting || busy
    if (connectionBusy && !connected) {
        DsLoadingRow(stringResource(if (initialConnecting || reconnecting) R.string.workspace_runtime_connecting
            else R.string.runtime_host_operation_pending))
    } else if (!connected) {
        DsConnectionNotice(
            title = stringResource(R.string.runtime_host_disconnected),
            detail = error,
            actionLabel = stringResource(R.string.workspace_runtime_reconnect),
            onAction = { control(R.string.runtime_host_connect_error, connecting = true) { RuntimeHostClient.connect(app) } }
        )
    }
    if (connected) error?.let { DsHintBanner(text = it, tone = DsStatusTone.WARNING) }
    requested?.let { Text(stringResource(R.string.runtime_host_pending, it), style = AgclioDesign.typography.rowSubtitle) }

    val targets by androidx.compose.runtime.produceState<List<BackgroundTarget>>(
        initialValue = emptyList(),
        key1 = context,
    ) {
        value = withContext(Dispatchers.IO) {
            buildList {
                if (AndroidHostRuntime.available() && AndroidHostRuntime.rustAvailable(context))
                    add(BackgroundTarget(null, LinuxExecPolicy.DEFAULT))
                LinuxTerminalRuntime.entries.filter { LinuxEnvironmentManager.installed(context, it) }.forEach { distro ->
                    LinuxExecPolicy.selectable.filter { LinuxEnvironmentManager.canExecute(context, it) }.forEach { policy ->
                        add(BackgroundTarget(distro, policy))
                    }
                }
            }
        }
    }
    DsSettingsGroup(2, containerColor = cardBg, dividerStartIndent = 54.dp) { index ->
        when (index) {
            0 -> DsSettingsRow(title = stringResource(R.string.runtime_host_stop_all), icon = DsRoundedIcons.Stop, destructive = true,
                enabled = connected && !busy && status?.sessions?.any { it.phase.active && it.packageAction == null && it.generation == status?.generation } == true, showChevron = false,
                onClick = { stoppingAll = status?.generation })
            else -> {
                DsSettingsRow(title = stringResource(R.string.runtime_host_start),
                    icon = DsRoundedIcons.Play, enabled = targets.isNotEmpty() && connected && !busy && requested == null &&
                        (status?.activeCount ?: 0) < 4, showChevron = true, onClick = { command = ""; target = targets.firstOrNull() })
            }
        }
    }
    FeatureGuideRow(title = stringResource(R.string.linux_guide_host_title),
        subtitle = stringResource(R.string.linux_guide_host_subtitle), onClick = { showGuide = true })
    if (showGuide) FeatureGuideDialog(title = stringResource(R.string.linux_guide_host_title),
        onDismiss = { showGuide = false }) {
        FeatureGuideSection(stringResource(R.string.linux_settings_background_tasks),
            stringResource(R.string.runtime_host_boundary),
            stringResource(R.string.runtime_host_command_hint),
            stringResource(R.string.runtime_host_stop_hint))
        FeatureGuideSection(stringResource(R.string.runtime_local_executions_title),
            stringResource(R.string.runtime_local_executions_boundary))
        FeatureGuideSection(stringResource(R.string.runtime_native_inventory_title),
            stringResource(R.string.runtime_native_inventory_boundary),
            stringResource(R.string.linux_guide_services))
    }
    val sessions = status?.sessions.orEmpty()
    if (sessions.isNotEmpty()) {
        DsSectionHeader(stringResource(R.string.linux_settings_background_tasks))
        DsSettingsGroup(sessions.size, containerColor = cardBg, dividerStartIndent = 54.dp) { index ->
            val session = sessions[index]
            val label = stringResource(session.phase.runtimeHostStatusRes(connected))
            val kind = stringResource(when (session.kind) {
                RuntimeHostKind.COMMAND -> R.string.runtime_host_kind_command
                RuntimeHostKind.ANDROID_PTY, RuntimeHostKind.LINUX_PTY, RuntimeHostKind.TERMUX_PTY -> R.string.runtime_host_kind_pty
                RuntimeHostKind.TERMUX -> R.string.runtime_host_kind_termux
                RuntimeHostKind.SSH -> R.string.runtime_host_kind_ssh
            })
            DsSettingsRow(title = session.environment + " · " + session.executor,
                subtitle = listOfNotNull(kind, label, session.packageAction, session.packageName?.takeIf { it.isNotBlank() },
                    session.exitCode?.let { "exit=$it" }).joinToString(" · "),
                icon = DsRoundedIcons.Terminal,
                showChevron = true, onClick = { detailId = session.requestId })
        }
    }
    DsSectionHeader(stringResource(R.string.runtime_local_executions_title))
    val activeLocal = localExecutions.filter { it.phase in setOf(RuntimeExecutionPhase.LAUNCHING,
        RuntimeExecutionPhase.RUNNING, RuntimeExecutionPhase.STOPPING) }
    val recentLocal = localExecutions.filterNot { it in activeLocal }.take(8)
    val visibleLocal = activeLocal + recentLocal
    if (visibleLocal.isEmpty()) Text(stringResource(R.string.runtime_local_executions_empty),
        style = AgclioDesign.typography.rowSubtitle)
    if (visibleLocal.isNotEmpty()) DsSettingsGroup(visibleLocal.size, containerColor = cardBg, dividerStartIndent = 54.dp) { index ->
        val item = visibleLocal[index]
        val phase = stringResource(when (item.phase) {
            RuntimeExecutionPhase.LAUNCHING -> R.string.runtime_host_starting
            RuntimeExecutionPhase.RUNNING -> R.string.runtime_host_running
            RuntimeExecutionPhase.STOPPING -> R.string.runtime_host_stopping
            RuntimeExecutionPhase.EXITED -> R.string.runtime_local_execution_exited
            RuntimeExecutionPhase.CANCELLED -> R.string.runtime_host_cancelled
            RuntimeExecutionPhase.FAILED -> R.string.runtime_host_failed
            RuntimeExecutionPhase.LOST -> R.string.runtime_host_unknown
        })
        val role = stringResource(when (item.owner.role) {
            RuntimeExecutionRole.UNSPECIFIED -> R.string.runtime_local_role_unspecified
            RuntimeExecutionRole.COMMAND -> R.string.runtime_host_kind_command
            RuntimeExecutionRole.ACP_SESSION -> R.string.runtime_local_role_acp_session
            RuntimeExecutionRole.ACP_PROBE -> R.string.runtime_local_role_acp_probe
            RuntimeExecutionRole.ACP_TERMINAL -> R.string.runtime_local_role_acp_terminal
            RuntimeExecutionRole.OPENCODE_SERVER -> R.string.runtime_local_role_opencode
            RuntimeExecutionRole.SHARED_BRIDGE -> R.string.runtime_local_role_bridge
            RuntimeExecutionRole.HOST_PTY -> R.string.runtime_host_kind_pty
        })
        val agent = when (item.owner.agent) {
            RuntimeExecutionAgent.AGY -> "Antigravity"
            RuntimeExecutionAgent.CODEX -> "Codex"
            RuntimeExecutionAgent.CLAUDE -> "Claude Code"
            RuntimeExecutionAgent.OPENCODE -> "OpenCode"
            RuntimeExecutionAgent.DSH -> "DeepSeek Harness"
            RuntimeExecutionAgent.OTHER -> stringResource(R.string.runtime_local_agent_other)
            null -> null
        }
        val environment = item.runtimeId ?: stringResource(R.string.runtime_local_execution_unspecified)
        DsSettingsRow(title = listOfNotNull(agent?.takeUnless { item.owner.role == RuntimeExecutionRole.OPENCODE_SERVER }, role).joinToString(" · "),
            subtitle = listOfNotNull(environment, phase,
                item.exitCode?.let { "exit=$it" }).joinToString(" · "),
            icon = DsRoundedIcons.Terminal, showChevron = false)
    }
    DsSectionHeader(stringResource(R.string.runtime_native_inventory_title))
    val nativeRows = nativeInventory?.entries
    if (hostGeneration == null) Text(stringResource(R.string.runtime_native_host_unavailable),
        style = AgclioDesign.typography.rowSubtitle)
    else if (nativeRows == null) Text(stringResource(R.string.runtime_host_unknown),
        style = AgclioDesign.typography.rowSubtitle)
    else if (nativeRows.isNotEmpty()) DsSettingsGroup(nativeRows.size, containerColor = cardBg, dividerStartIndent = 54.dp) { index ->
        val row = nativeRows[index]
        val name = when (row.agent) {
            RuntimeExecutionAgent.CODEX -> "Codex App Server"
            RuntimeExecutionAgent.CLAUDE -> "Claude Code"
            RuntimeExecutionAgent.AGY -> "AGY Hub"
            RuntimeExecutionAgent.OPENCODE -> "OpenCode"
            RuntimeExecutionAgent.DSH -> "DeepSeek DSH"
            RuntimeExecutionAgent.OTHER -> stringResource(R.string.runtime_local_agent_other)
        }
        val sameHub = row.agent == RuntimeExecutionAgent.AGY && hostGeneration == hubStatus.hostGeneration &&
            row.generation != null && row.generation == hubStatus.generation &&
            row.runtimeId != null && row.runtimeId == hubStatus.runtimeId
        val phase = if (sameHub && row.phase == NativeServicePhase.STARTING) {
            when (hubStatus.phase) {
                LocalServerManager.AgyHubPreviewPhase.READY -> NativeServicePhase.LIVE
                LocalServerManager.AgyHubPreviewPhase.UNREACHABLE -> NativeServicePhase.UNKNOWN
                else -> row.phase
            }
        } else row.phase
        val label = stringResource(phase.toVisualStatus().labelRes)
        DsSettingsRow(title = name,
            subtitle = listOfNotNull(
                hubStatus.runtimeLabel.takeIf { sameHub } ?: row.runtimeId,
                label,
                row.pendingTurns?.let { stringResource(R.string.runtime_native_pending_turns, it) },
                row.exitCode?.takeIf { AppBuildConfig.isDebug }?.let { "exit=$it" }
            ).joinToString(" · "),
            icon = DsRoundedIcons.Terminal, showChevron = false)
    }
    val nativeDiagnosticIds = nativeRows.orEmpty().mapNotNull { row ->
        row.sessionId?.take(8)?.let { "${row.agent.name} · $it" }
    }
    val hasHostDiagnostics = AppBuildConfig.isDebug && ((status != null && connected) || visibleLocal.isNotEmpty() || nativeDiagnosticIds.isNotEmpty())
    if (hasHostDiagnostics) {
        DsSettingsGroup(1) {
            DsSettingsRow(
                title = stringResource(R.string.linux_settings_diagnostics),
                showChevron = true,
                onClick = { showDiagnostics = true }
            )
        }
    }
    if (hasHostDiagnostics && showDiagnostics) {
        SettingsSheet(
            title = stringResource(R.string.linux_settings_diagnostics),
            onDismiss = { showDiagnostics = false }
        ) {
            if (status != null && connected) {
                val foregroundText = stringResource(if (status.foreground) R.string.runtime_host_foreground
                    else R.string.runtime_host_background)
                val wakeText = stringResource(if (status.wakeHeld) R.string.runtime_host_wake_on else R.string.runtime_host_wake_off)
                DsSectionFooter(stringResource(R.string.runtime_host_status, status.servicePid, status.activeCount,
                    foregroundText, wakeText))
            }
            if (visibleLocal.isNotEmpty()) {
                DsSectionHeader(stringResource(R.string.runtime_local_executions_title))
                DsSettingsGroup(visibleLocal.size) { index ->
                    val item = visibleLocal[index]
                    val identity = item.owner.conversationId?.let {
                        stringResource(R.string.runtime_local_conversation_id, it.take(8))
                    }
                    DsSettingsRow(
                        title = item.owner.role.name,
                        subtitle = listOfNotNull(identity, item.id.toString().take(8)).joinToString(" · ")
                    )
                }
            }
            if (nativeDiagnosticIds.isNotEmpty()) {
                DsSectionHeader(stringResource(R.string.runtime_native_inventory_title))
                DsSettingsGroup(nativeDiagnosticIds.size) { index ->
                    DsSettingsRow(title = nativeDiagnosticIds[index])
                }
            }
        }
    }
    target?.let { choice ->
        var chooseTarget by rememberSaveable { mutableStateOf(false) }
        val canStart = connected && choice in targets && command.isNotBlank() && command.toByteArray().size <= 8192
        SettingsSheet(
            title = stringResource(if (chooseTarget) R.string.linux_settings_distribution else R.string.runtime_host_start),
            subtitle = if (chooseTarget) null else stringResource(R.string.runtime_host_command_hint),
            dismissible = !chooseTarget,
            onDismiss = { if (!chooseTarget) target = null },
            leading = {
                DsTopBarIconButton(
                    icon = if (chooseTarget) DsRoundedIcons.Back else DsRoundedIcons.Close,
                    contentDescription = stringResource(R.string.linux_dns_cancel),
                    onClick = { if (chooseTarget) chooseTarget = false else target = null }
                )
            },
            headerActions = {
                if (!chooseTarget) {
                    DsTopBarIconButton(
                        icon = DsRoundedIcons.Play,
                        contentDescription = stringResource(R.string.runtime_host_start),
                        enabled = canStart,
                        onClick = {
                            target = null
                            error = null
                            try {
                                // startForegroundService is called from this visible user action.
                                requested = RuntimeHostClient.start(context, command, choice.distro, choice.policy)
                            } catch (failure: Exception) {
                                error = failure.message?.takeIf { it.isNotBlank() }
                                    ?: context.getString(R.string.runtime_host_submit_error)
                            }
                        }
                    )
                }
            }
        ) {
            BackHandler(enabled = chooseTarget) { chooseTarget = false }
            DsMorphingContent(
                targetState = chooseTarget,
                modifier = Modifier.fillMaxWidth(),
                direction = { _, to -> if (to) 1 else -1 },
                label = "runtime_host_target"
            ) { choosing ->
                Column(modifier = if (choosing) Modifier.selectableGroup() else Modifier) {
                    if (choosing) {
                        targets.forEach { item ->
                            DsChoiceRow(title = item.title, selected = item == choice, onClick = {
                                target = item
                                chooseTarget = false
                            })
                        }
                    } else {
                        if (targets.size in 2..5) {
                            DsAnchoredChoiceRow(
                                title = stringResource(R.string.linux_settings_distribution),
                                options = targets.map { DsSegmentOption(it, it.title) },
                                selected = choice,
                                onSelect = { target = it }
                            )
                        } else {
                            DsSettingsRow(
                                title = stringResource(R.string.linux_settings_distribution),
                                trailingText = choice.title,
                                showChevron = targets.size > 5,
                                onClick = if (targets.size > 5) ({ chooseTarget = true }) else null
                            )
                        }
                        DsTextField(
                            label = stringResource(R.string.runtime_host_command),
                            value = command,
                            onValueChange = { command = it },
                            singleLine = false,
                            minLines = 2,
                            maxLines = 6,
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                }
            }
        }
    }
    detailId?.let { id ->
        var showLogs by rememberSaveable(id) { mutableStateOf(false) }
        val session = status?.sessions?.firstOrNull { it.requestId == id }
        SettingsSubPage(title = session?.environment ?: id, onBack = { detailId = null }) {
            if (session != null) {
                DsSettingsGroup(1, containerColor = cardBg) {
                    DsSettingsRow(title = session.executor, subtitle = stringResource(session.phase.runtimeHostStatusRes(connected)),
                        icon = DsRoundedIcons.Terminal)
                }
                session.executionId?.let { SettingsSectionFooter(it) }
                session.detail?.let { Hint(it) }
                if (session.outputTail.isNotEmpty()) {
                    DsSettingsGroup(1) {
                        DsSettingsRow(
                            title = stringResource(R.string.runtime_host_output_tail),
                            icon = DsRoundedIcons.Terminal,
                            showChevron = true,
                            onClick = { showLogs = true }
                        )
                    }
                }
                if (connected && !busy && session.phase.active && session.packageAction == null &&
                    session.phase != RuntimeHostPhase.STOPPING && session.generation == status?.generation) {
                    DsSettingsGroup(1, containerColor = cardBg) {
                        DsSettingsRow(title = stringResource(R.string.runtime_host_stop_one),
                            icon = DsRoundedIcons.Stop, destructive = true, onClick = { stoppingSession = session })
                    }
                }
            } else Hint(stringResource(R.string.runtime_host_unknown))
        }
        if (showLogs && session != null && session.outputTail.isNotEmpty()) {
            SettingsSheet(
                title = stringResource(R.string.runtime_host_output_tail),
                onDismiss = { showLogs = false }
            ) {
                DsLogPanel(lines = session.outputTail.lines(), containerColor = Color.Transparent) { line ->
                    Text(text = line, style = AgclioDesign.typography.codeBlock)
                }
            }
        }
    }
    stoppingSession?.let { session ->
        DsConfirmDialog(title = stringResource(R.string.runtime_host_stop_one),
            message = stringResource(R.string.runtime_host_stop_one_hint) + "\n" + session.requestId,
            confirmLabel = stringResource(R.string.runtime_host_stop_one),
            dismissLabel = stringResource(R.string.linux_dns_cancel), destructive = true,
            confirmEnabled = connected && !busy && status != null && status.generation == session.generation &&
                status.sessions.any { it.requestId == session.requestId && it.phase.active && it.packageAction == null },
            onDismiss = { stoppingSession = null }, onConfirm = {
                stoppingSession = null
                detailId = null
                control(R.string.runtime_host_stop_error) { RuntimeHostClient.stop(app, session.requestId, session.generation) }
            })
    }
    stoppingAll?.let { generation ->
        DsConfirmDialog(title = stringResource(R.string.runtime_host_stop_all),
            confirmLabel = stringResource(R.string.runtime_host_stop_all), dismissLabel = stringResource(R.string.linux_dns_cancel),
            message = stringResource(R.string.runtime_host_stop_hint), destructive = true,
            confirmEnabled = connected && !busy && status != null && status.generation == generation && status.sessions.any { it.phase.active && it.packageAction == null && it.generation == generation },
            onDismiss = { stoppingAll = null }, onConfirm = {
                stoppingAll = null
                control(R.string.runtime_host_stop_error) { RuntimeHostClient.stopAll(app, generation) }
            })
    }
}
