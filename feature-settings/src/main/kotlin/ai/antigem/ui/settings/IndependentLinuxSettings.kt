package ai.antigem.ui.settings

import androidx.compose.foundation.layout.fillMaxWidth
import ai.antigem.ui.designsystem.DsEmptyStateKind
import ai.antigem.ui.designsystem.DsStatusTone
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.Icon
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

import ai.antigem.ui.designsystem.DsHintBanner

import ai.antigem.theme.AntiGemDesign

import ai.antigem.core.resources.R
import ai.antigem.data.local.LinuxEnvironmentBusyException
import ai.antigem.data.local.LinuxEnvironmentManager
import ai.antigem.data.local.LinuxEnvironmentUnconfirmedException
import ai.antigem.data.local.LinuxExecPolicy
import ai.antigem.data.local.LinuxExecutorPreference
import ai.antigem.data.local.LinuxInstallPhase
import ai.antigem.data.local.LinuxMaintenanceOperation
import ai.antigem.ui.designsystem.DsConfirmDialog
import androidx.compose.runtime.LaunchedEffect
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout
import ai.antigem.data.local.LinuxTerminalRuntime
import ai.antigem.data.local.LocalTerminalManager
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.data.local.RuntimeToolCompatibility
import ai.antigem.data.local.RuntimeToolReport
import ai.antigem.data.local.ToolProbeState
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsSectionHeader
import ai.antigem.data.local.LocalEnvironmentManager
import ai.antigem.data.local.LinuxInstallStatus
import ai.antigem.data.local.RuntimeEnvironmentType
import ai.antigem.ui.components.LinuxDistroBrandLogo
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsEmptyState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.launch
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import ai.antigem.ui.designsystem.DsSegmentOption
import ai.antigem.ui.designsystem.DsSlidingSelector
import ai.antigem.ui.designsystem.DsSlidingSelectorStyle

private enum class LinuxDetailPage { OVERVIEW, NETWORK, BACKUP, MAINTENANCE }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun IndependentLinuxSettings(
    cardBg: Color,
    onOpenTerminal: () -> Unit,
    onInstallTermux: () -> Unit
) {
    val context = LocalContext.current
    val states by LinuxEnvironmentManager.states.collectAsState()
    val builtinState by LocalEnvironmentManager.installerState.collectAsState()
    var detail by remember { mutableStateOf<Pair<LinuxTerminalRuntime, Boolean>?>(null) }
    val currentRuntime = RuntimeEnvironments.current(context)
    val currentDistro = RuntimeEnvironments.independentDistro(currentRuntime)
    val builtinInstalled = remember(context, builtinState, detail) {
        LocalEnvironmentManager.isTermuxInstalled(context)
    }
    val installed = remember(context, states, detail) {
        LinuxTerminalRuntime.entries.filter { LinuxEnvironmentManager.installedImage(context, it) != null }
    }
    val available = LinuxTerminalRuntime.entries.filterNot { it in installed }
    val canInstall = LinuxEnvironmentManager.canInstall()
    val installedLabel = stringResource(R.string.linux_catalog_installed)
    val currentLabel = stringResource(R.string.linux_catalog_current)
    val downloadLabel = stringResource(R.string.linux_independent_install)

    if (installed.isNotEmpty() || builtinInstalled) {
        DsSectionHeader(installedLabel)
        DsSettingsGroup(installed.size + if (builtinInstalled) 1 else 0, containerColor = cardBg) { index ->
            if (index == installed.size) {
                DsSettingsRow(
                    title = stringResource(R.string.linux_catalog_builtin),
                    subtitle = if (currentRuntime.identity.type == RuntimeEnvironmentType.TERMUX) currentLabel else installedLabel,
                    icon = DsRoundedIcons.Terminal, onClick = onInstallTermux
                )
            } else {
                val distro = installed[index]
                DsSettingsRow(
                    title = distro.title,
                    subtitle = linuxInstallLabel(states[distro],
                        if (distro == currentDistro) currentLabel else installedLabel),
                    leading = { LinuxDistroBrandLogo(distro.name) },
                    onClick = { detail = distro to false }
                )
            }
        }
    }
    if (available.isNotEmpty() || !builtinInstalled) {
        DsSectionHeader(stringResource(R.string.linux_catalog_available))
        DsSettingsGroup(available.size + if (builtinInstalled) 0 else 1, containerColor = cardBg) { index ->
            if (index == available.size) {
                DsSettingsRow(
                    title = stringResource(R.string.linux_catalog_builtin),
                    subtitle = downloadLabel, icon = DsRoundedIcons.Terminal,
                    trailing = { DsIconButton(icon = DsRoundedIcons.Download, label = downloadLabel,
                        onClick = onInstallTermux) }, onClick = onInstallTermux
                )
            } else {
                val distro = available[index]
                val state = states[distro]
                val busy = state?.phase?.busy == true
                val fallback = if (canInstall) downloadLabel else stringResource(R.string.linux_catalog_unsupported)
                DsSettingsRow(
                    title = distro.title,
                    subtitle = linuxInstallLabel(state, fallback),
                    leading = { LinuxDistroBrandLogo(distro.name) },
                                        trailing = if (canInstall && !busy) {
                        { DsIconButton(icon = DsRoundedIcons.Download, label = downloadLabel,
                            onClick = { detail = distro to true }) }
                    } else null,
                    onClick = { detail = distro to false }
                )
            }
        }
    }
    detail?.let { (distro, installRequested) ->
        SettingsSubPage(title = distro.title, onBack = { detail = null }) {
            IndependentLinuxDetail(cardBg, onOpenTerminal, distro, installRequested)
        }
    }
}

@Composable
internal fun linuxInstallLabel(status: LinuxInstallStatus?, fallback: String): String =
    when (status?.phase) {
        LinuxInstallPhase.DOWNLOADING -> listOfNotNull(
            if (status.percent > 0) stringResource(R.string.linux_independent_downloading, status.percent)
            else stringResource(R.string.linux_independent_download_pending), status.detail).joinToString(" · ")
        LinuxInstallPhase.EXTRACTING -> stringResource(R.string.linux_independent_extracting)
        LinuxInstallPhase.VERIFYING -> stringResource(R.string.linux_maintenance_verifying)
        LinuxInstallPhase.MAINTAINING -> stringResource(R.string.linux_maintenance_working)
        LinuxInstallPhase.FAILED -> stringResource(R.string.linux_independent_failed, status.error.orEmpty())
        LinuxInstallPhase.CANCELLED -> stringResource(R.string.linux_maintenance_cancelled)
        else -> fallback
    }

@Composable
private fun IndependentLinuxDetail(
    cardBg: Color,
    onOpenTerminal: () -> Unit,
    selected: LinuxTerminalRuntime,
    installRequested: Boolean
) {
    val context = LocalContext.current
    val states by LinuxEnvironmentManager.states.collectAsState()
    var preference by remember(selected) {
        mutableStateOf(LinuxEnvironmentManager.executorPreference(context, selected))
    }
    var openPolicy by remember(selected) { mutableStateOf<LinuxExecPolicy?>(null) }
    val supported = LinuxEnvironmentManager.canExecute(context, preference)
    val executorScope = rememberCoroutineScope()
    var savingExecutor by remember(selected) { mutableStateOf(false) }
    var executorError by remember(selected) { mutableStateOf<String?>(null) }
    fun executorFailureMessage(failure: Exception): String? = when (failure) {
        is LinuxEnvironmentUnconfirmedException -> context.getString(R.string.linux_executor_cleanup_unconfirmed)
        is LinuxEnvironmentBusyException -> context.getString(R.string.linux_executor_busy_after_release)
        else -> failure.message
    }
    val canInstall = LinuxEnvironmentManager.canInstall()
    var pendingInstall by remember(selected) { mutableStateOf(installRequested) }
    var page by remember(selected) { mutableStateOf(LinuxDetailPage.OVERVIEW) }
    var showGuide by remember { mutableStateOf(false) }
    var report by remember { mutableStateOf<Pair<LinuxTerminalRuntime, LinuxEnvironmentManager.EnvironmentReport>?>(null) }
    var diagnosticError by remember { mutableStateOf<String?>(null) }
    var refresh by remember { mutableStateOf(0) }
    var backupBusy by remember { mutableStateOf(false) }
    var confirmation by remember { mutableStateOf<Triple<LinuxTerminalRuntime, LinuxMaintenanceOperation, String?>?>(null) }
    val selectedStatus = states[selected]
    LaunchedEffect(selected, selectedStatus, refresh) {
        val distro = selected
        if (report?.first != distro) report = null
        diagnosticError = null
        if (selectedStatus?.phase?.busy != true) {
            try {
                val info = withTimeout(8_000L) {
                    LinuxEnvironmentManager.inspectEnvironment(context, distro)
                }
                report = distro to info
                if (pendingInstall) {
                    pendingInstall = false
                    if (info.state == "NOT_INSTALLED" && info.admission == "IDLE" && canInstall)
                        LinuxEnvironmentManager.start(context, distro)
                }
            } catch (_: TimeoutCancellationException) {
                pendingInstall = false
                diagnosticError = "读取环境状态超时，请稍后重试或检查运行中的终端会话"
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) {
                pendingInstall = false
                diagnosticError = error.message ?: "Environment inspection failed"
            }
        }
    }
    LaunchedEffect(selected, selectedStatus, preference, refresh) {
        openPolicy = null
        if (LinuxEnvironmentManager.installed(context, selected)) {
            try {
                openPolicy = withTimeout(8_000L) {
                    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                        LinuxEnvironmentManager.configuredExecutorPolicy(context, selected)
                    }
                }
            } catch (_: TimeoutCancellationException) {
                executorError = "读取执行器状态超时，请稍后重试"
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) { executorError = failure.message }
        }
    }
    var ticketDiagnostics by remember(selected) { mutableStateOf<List<String>?>(null) }
    val unresolvedTickets = report?.second?.tickets.orEmpty()
    LaunchedEffect(selected, page, unresolvedTickets) {
        ticketDiagnostics = null
        if (page == LinuxDetailPage.MAINTENANCE && unresolvedTickets.isNotEmpty()) {
            try {
                ticketDiagnostics = withTimeout(8_000L) {
                    LinuxEnvironmentManager.inspectExecutionTickets(context, selected, unresolvedTickets)
                }
            } catch (_: TimeoutCancellationException) {
                // The overview and raw records remain available.
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { /* Keep the raw record IDs. */ }
        }
    }
    Column(verticalArrangement = Arrangement.spacedBy(SettingsDesign.GroupSpacing)) {
        val tabOptions = listOf(
            DsSegmentOption(LinuxDetailPage.OVERVIEW, "概览"),
            DsSegmentOption(LinuxDetailPage.NETWORK, "网络"),
            DsSegmentOption(LinuxDetailPage.BACKUP, "备份"),
            DsSegmentOption(LinuxDetailPage.MAINTENANCE, "维护")
        )
        DsSlidingSelector(
            options = tabOptions,
            selected = page,
            onSelect = { if (!backupBusy) page = it },
            equalWidth = true,
            style = DsSlidingSelectorStyle.HighContrast,
            modifier = Modifier.fillMaxWidth()
        )
        if (!supported) DsHintBanner(text = stringResource(R.string.linux_independent_unavailable), tone = DsStatusTone.WARNING)
        val inspected = report?.takeIf { it.first == selected }?.second
        diagnosticError?.let { DsHintBanner(text = it, tone = DsStatusTone.WARNING) }
        val status = inspected?.let { info ->
            when (info.state) {
                "NOT_INSTALLED" -> stringResource(R.string.linux_maintenance_absent)
                "INSTALLED" -> stringResource(R.string.linux_maintenance_installed)
                "OLD_IMAGE" -> stringResource(R.string.linux_maintenance_old)
                "DAMAGED" -> stringResource(R.string.linux_maintenance_damaged)
                "EXECUTOR_UNAVAILABLE" -> stringResource(R.string.linux_independent_unavailable)
                "IN_USE" -> stringResource(R.string.linux_maintenance_in_use)
                "MAINTENANCE" -> stringResource(R.string.linux_maintenance_working)
                "IN_USE_OR_MAINTENANCE" -> stringResource(R.string.linux_maintenance_occupied)
                "UNCONFIRMED" -> stringResource(R.string.linux_maintenance_unconfirmed)
                "INTERRUPTED" -> stringResource(R.string.linux_maintenance_interrupted)
                else -> info.state
            }
        } ?: stringResource(R.string.linux_settings_reading)
        val statusLabel = linuxInstallLabel(selectedStatus, status)
        DsSettingsGroup(1, containerColor = cardBg) {
            DsSettingsRow(title = selected.title, subtitle = statusLabel,
                leading = { LinuxDistroBrandLogo(selected.name) })
        }
        if (selectedStatus?.phase?.busy == true) {
            if (selectedStatus.phase == LinuxInstallPhase.DOWNLOADING && selectedStatus.percent > 0) {
                ai.antigem.ui.designsystem.DsProgress(
                    progress = (selectedStatus.percent / 100f).coerceIn(0f, 1f),
                    label = selectedStatus.detail ?: stringResource(R.string.linux_independent_downloading, selectedStatus.percent),
                    showPercent = true
                )
            } else {
                ai.antigem.ui.designsystem.DsIndeterminateProgress(statusLabel)
            }
        }
        inspected?.detail?.let { DsHintBanner(text = it, tone = DsStatusTone.WARNING) }
        var pendingForceExecutor by remember(selected) { mutableStateOf<LinuxExecutorPreference?>(null) }
        var pendingMigrateExecutor by remember(selected) { mutableStateOf<LinuxExecutorPreference?>(null) }
        val busy = selectedStatus?.phase?.busy == true || backupBusy
        val idle = inspected?.admission == "IDLE" && !busy
        val installed = inspected?.installedImage != null
        val interrupted = inspected?.state == "INTERRUPTED"
        DsSectionHeader(stringResource(R.string.linux_executor_title))
        DsSettingsGroup(LinuxExecutorPreference.entries.size, modifier = Modifier.selectableGroup(), containerColor = cardBg) { index ->
            val choice = LinuxExecutorPreference.entries[index]
            val resolvedAutoPolicy = openPolicy
            val packaged = LinuxEnvironmentManager.canExecute(context, choice)
            val available = LinuxEnvironmentManager.canSelectExecutor(context, selected, choice)
            val requiresMigration = !available && LinuxEnvironmentManager.requiresHardlinkMigration(context, selected, choice)
            val title = when (choice) {
                LinuxExecutorPreference.AUTO -> stringResource(R.string.settings_terminal_shell_auto)
                LinuxExecutorPreference.CREST -> "Crest"
                LinuxExecutorPreference.PROOT -> "PRoot"
                LinuxExecutorPreference.BURROW -> stringResource(R.string.linux_executor_burrow_experimental)
            }
            DsSettingsRow(title = title,
                modifier = Modifier.semantics {
                    role = Role.RadioButton
                    this.selected = preference == choice
                },
                subtitle = when {
                    !packaged -> stringResource(R.string.linux_executor_not_available)
                    requiresMigration -> stringResource(R.string.linux_executor_migration_hint)
                    !available -> stringResource(R.string.linux_executor_format_incompatible)
                    choice == LinuxExecutorPreference.AUTO -> if (preference == choice && resolvedAutoPolicy != null)
                        stringResource(R.string.linux_executor_auto_resolved,
                            when (resolvedAutoPolicy) {
                                LinuxExecPolicy.KERNEL_EXEC -> "PRoot"
                                LinuxExecPolicy.BURROW -> stringResource(R.string.linux_executor_burrow_experimental)
                                LinuxExecPolicy.DEFAULT -> "Crest"
                            })
                    else stringResource(R.string.linux_executor_auto_description)
                    choice == LinuxExecutorPreference.BURROW -> stringResource(R.string.linux_executor_burrow_limitations)
                    else -> stringResource(R.string.linux_executor_explicit_description)
                },
                trailing = {
                    if (preference == choice) {
                        Icon(DsRoundedIcons.Check, contentDescription = null, modifier = Modifier.size(24.dp))
                    } else {
                        Spacer(Modifier.size(24.dp))
                    }
                },
                enabled = (available || requiresMigration) && !busy && !savingExecutor,
                onClick = {
                    if (choice != preference && !savingExecutor) {
                        if (requiresMigration) {
                            pendingMigrateExecutor = choice
                        } else {
                            savingExecutor = true
                            executorError = null
                            executorScope.launch {
                                try {
                                    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                                        LinuxEnvironmentManager.setExecutorPreference(context, selected, choice)
                                    }
                                    openPolicy = null
                                    preference = choice
                                    refresh++
                                } catch (cancelled: CancellationException) { throw cancelled }
                                catch (_: LinuxEnvironmentBusyException) {
                                    pendingForceExecutor = choice
                                }
                                catch (failure: Exception) {
                                    val needsMigration = failure is IllegalArgumentException &&
                                        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                                            LinuxEnvironmentManager.requiresHardlinkMigration(context, selected, choice)
                                        }
                                    if (needsMigration) {
                                        pendingMigrateExecutor = choice
                                    } else {
                                        executorError = executorFailureMessage(failure)
                                    }
                                    refresh++
                                }
                                finally { savingExecutor = false }
                            }
                        }
                    }
                })
        }
        if (savingExecutor) {
            ai.antigem.ui.designsystem.DsIndeterminateProgress(stringResource(R.string.linux_executor_switching))
        }
        executorError?.let { DsHintBanner(text = it, tone = DsStatusTone.WARNING) }
        val actions = mutableListOf<Triple<String, androidx.compose.ui.graphics.vector.ImageVector, () -> Unit>>()
        val maintenance = mutableListOf<Pair<String, LinuxMaintenanceOperation>>()
        run {
            if (busy) {
                if (selectedStatus?.phase?.cancellable == true)
                    actions.add(Triple(stringResource(R.string.linux_maintenance_cancel), DsRoundedIcons.Stop) { LinuxEnvironmentManager.cancel(selected) })
            } else if (idle && interrupted || !busy && inspected?.admission == "UNCONFIRMED") {
                actions.add(Triple(stringResource(R.string.linux_maintenance_recover), DsRoundedIcons.Refresh) { confirmation = Triple(selected, LinuxMaintenanceOperation.RECOVER, null) })
            } else if (idle && inspected?.state == "NOT_INSTALLED" && canInstall) {
                actions.add(Triple(stringResource(R.string.linux_independent_install), DsRoundedIcons.Download) { LinuxEnvironmentManager.start(context, selected) })
            } else if (inspected != null && !interrupted) {
                if (installed && supported && openPolicy != null && !savingExecutor && inspected.tickets.isEmpty() &&
                    inspected.state in setOf("INSTALLED", "OLD_IMAGE", "IN_USE")) {
                    actions.add(Triple(stringResource(R.string.linux_independent_open), DsRoundedIcons.Terminal) {
                        LocalTerminalManager.openStandaloneLinuxTerminal(context, selected)
                        onOpenTerminal()
                    })
                }
                if (idle && inspected.state != "NOT_INSTALLED" && inspected.identity != null) {
                    maintenance.add(stringResource(R.string.linux_maintenance_repair) to LinuxMaintenanceOperation.REPAIR)
                    if (canInstall) maintenance.add(stringResource(R.string.linux_maintenance_reset) to LinuxMaintenanceOperation.RESET)
                    maintenance.add(stringResource(R.string.linux_maintenance_delete) to LinuxMaintenanceOperation.DELETE)
                }
            }
        }
        if (!busy && !installed && (inspected == null || inspected.state == "NOT_INSTALLED") && actions.isEmpty()) {
            DsSettingsGroup(1, containerColor = cardBg) {
                DsSettingsRow(title = stringResource(R.string.linux_independent_install),
                    subtitle = if (!canInstall) stringResource(R.string.linux_catalog_unsupported) else statusLabel,
                    icon = DsRoundedIcons.Download, enabled = false)
            }
        }
        if (actions.isNotEmpty()) DsSettingsGroup(actions.size, containerColor = cardBg) { index ->
            val action = actions[index]
            DsSettingsRow(title = action.first, icon = action.second, onClick = action.third)
        }
        if (page == LinuxDetailPage.OVERVIEW) {
            DsSectionHeader(stringResource(R.string.linux_settings_system))
            LinuxSystemManagementSettings(cardBg, selected, openPolicy,
                enabled = installed && !busy && !interrupted && !savingExecutor, onOpenTerminal = onOpenTerminal,
                onOpenNetwork = { page = LinuxDetailPage.NETWORK })
            FeatureGuideRow(title = stringResource(R.string.linux_guide_title),
                subtitle = stringResource(R.string.linux_guide_subtitle), onClick = { showGuide = true })
            if (showGuide) LinuxEnvironmentGuide(onDismiss = { showGuide = false })
        }
        if (page == LinuxDetailPage.NETWORK) {
            IndependentLinuxNetworkSettings(cardBg, selected)
        }
        if (page == LinuxDetailPage.BACKUP) {
            LinuxEnvironmentBackupSettings(cardBg, selected, inspected,
                maintenanceBusy = selectedStatus?.phase?.busy == true,
                onBusyChanged = { active -> backupBusy = active; if (!active) refresh++ })
        }
        if (page == LinuxDetailPage.MAINTENANCE) {
            DsSectionHeader(stringResource(R.string.linux_settings_repair_reset))
            if (maintenance.isEmpty()) DsEmptyState(icon = DsRoundedIcons.Settings, title = statusLabel, kind = DsEmptyStateKind.INLINE)
            else DsSettingsGroup(maintenance.size, containerColor = cardBg) { index ->
                val (label, operation) = maintenance[index]
                DsSettingsRow(title = label,
                    icon = if (operation == LinuxMaintenanceOperation.DELETE) DsRoundedIcons.Delete else DsRoundedIcons.Refresh,
                    destructive = operation == LinuxMaintenanceOperation.RESET || operation == LinuxMaintenanceOperation.DELETE,
                    onClick = { confirmation = Triple(selected, operation, inspected?.identity) })
            }
            DsSectionHeader(stringResource(R.string.linux_settings_diagnostics))
            val scope = rememberCoroutineScope()
            var running by remember { mutableStateOf<Pair<LinuxTerminalRuntime, LinuxExecPolicy>?>(null) }
            var last by remember { mutableStateOf<Pair<Pair<LinuxTerminalRuntime, LinuxExecPolicy>, RuntimeToolReport>?>(null) }
            val targets = if (LinuxEnvironmentManager.installed(context, selected) &&
                selectedStatus?.phase?.busy != true)
                LinuxExecPolicy.entries.filter { LinuxEnvironmentManager.canExecute(context, it) }.map { selected to it }
                else emptyList()
            inspected?.let { info ->
                Text(stringResource(R.string.linux_maintenance_image, info.installedImage ?: "—", info.catalogImage),
                    style = AntiGemDesign.typography.rowSubtitle)
                (ticketDiagnostics ?: info.tickets).forEach { Text(it, style = AntiGemDesign.typography.rowSubtitle) }
            }
            if (targets.isNotEmpty()) {
                Text(stringResource(R.string.linux_tool_probe_title),
                    style = AntiGemDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.onSurfaceVariant)
                DsSettingsGroup(targets.size, containerColor = cardBg) { index ->
                    val target = targets[index]
                    val (distro, policy) = target
                    val backend = when (policy) {
                        LinuxExecPolicy.KERNEL_EXEC -> "PRoot"
                        LinuxExecPolicy.BURROW -> stringResource(R.string.linux_executor_burrow_experimental)
                        LinuxExecPolicy.DEFAULT -> "Crest"
                    }
                    DsSettingsRow(title = backend,
                        subtitle = stringResource(if (running == target) R.string.linux_tool_probe_running else R.string.linux_tool_probe_start),
                        icon = DsRoundedIcons.Terminal, enabled = running == null, showChevron = false,
                        onClick = {
                            if (running == null) {
                                running = target
                                last = null
                                scope.launch {
                                    try {
                                        val runtime = RuntimeEnvironments.independentLinux(context, distro, policy)
                                        last = target to RuntimeToolCompatibility.inspect(runtime)
                                    } finally { running = null }
                                }
                            }
                        })
                }
                last?.let { (target, report) ->
                    val backend = when (target.second) {
                        LinuxExecPolicy.KERNEL_EXEC -> "PRoot"
                        LinuxExecPolicy.BURROW -> stringResource(R.string.linux_executor_burrow_experimental)
                        LinuxExecPolicy.DEFAULT -> "Crest"
                    }
                    Text("${target.first.title} · $backend",
                        style = AntiGemDesign.typography.rowSubtitle)
                    Text(stringResource(if (report.complete) R.string.linux_tool_probe_complete else R.string.linux_tool_probe_incomplete),
                        style = AntiGemDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    report.checks.forEach { (name, result) ->
                        val label = stringResource(when (result) {
                            ToolProbeState.PASSED -> R.string.linux_tool_probe_passed
                            ToolProbeState.FAILED -> R.string.linux_tool_probe_failed
                            ToolProbeState.MISSING -> R.string.linux_tool_probe_missing
                            ToolProbeState.PRESENT -> R.string.linux_tool_probe_present
                            ToolProbeState.SKIPPED -> R.string.linux_tool_probe_skipped
                            ToolProbeState.UNKNOWN -> R.string.linux_tool_probe_unknown
                        })
                        Text("$name · $label", style = AntiGemDesign.typography.rowSubtitle,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
        pendingMigrateExecutor?.let { targetChoice ->
            val targetName = when (targetChoice) {
                LinuxExecutorPreference.AUTO -> stringResource(R.string.settings_terminal_shell_auto)
                LinuxExecutorPreference.CREST -> "Crest"
                LinuxExecutorPreference.PROOT -> "PRoot"
                LinuxExecutorPreference.BURROW -> stringResource(R.string.linux_executor_burrow_experimental)
            }
            DsConfirmDialog(
                title = stringResource(R.string.linux_executor_migration_title),
                message = stringResource(R.string.linux_executor_migration_message, selected.title, targetName),
                confirmLabel = stringResource(R.string.linux_executor_migration_confirm),
                dismissLabel = stringResource(R.string.accounts_ui_cancel),
                onDismiss = { pendingMigrateExecutor = null },
                onConfirm = {
                    pendingMigrateExecutor = null
                    savingExecutor = true
                    executorError = null
                    executorScope.launch {
                        try {
                            LinuxEnvironmentManager.releaseAndSetExecutorPreference(
                                context = context,
                                distro = selected,
                                preference = targetChoice,
                                migrateHardlinks = true,
                            )
                            openPolicy = null
                            preference = targetChoice
                            refresh++
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (busyFailure: LinuxEnvironmentBusyException) {
                            executorError = executorFailureMessage(busyFailure)
                            refresh++
                        } catch (failure: Exception) {
                            executorError = executorFailureMessage(failure)
                            refresh++
                        } finally {
                            savingExecutor = false
                        }
                    }
                }
            )
        }
        pendingForceExecutor?.let { targetChoice ->
            val targetName = when (targetChoice) {
                LinuxExecutorPreference.AUTO -> stringResource(R.string.settings_terminal_shell_auto)
                LinuxExecutorPreference.CREST -> "Crest"
                LinuxExecutorPreference.PROOT -> "PRoot"
                LinuxExecutorPreference.BURROW -> stringResource(R.string.linux_executor_burrow_experimental)
            }
            DsConfirmDialog(
                title = stringResource(R.string.linux_executor_in_use_title),
                message = stringResource(R.string.linux_executor_in_use_message, selected.title, targetName),
                confirmLabel = stringResource(R.string.linux_executor_stop_confirm),
                dismissLabel = stringResource(R.string.accounts_ui_cancel),
                onDismiss = { pendingForceExecutor = null },
                onConfirm = {
                    pendingForceExecutor = null
                    savingExecutor = true
                    executorError = null
                    executorScope.launch {
                        try {
                            LinuxEnvironmentManager.releaseAndSetExecutorPreference(context, selected, targetChoice)
                            openPolicy = null
                            preference = targetChoice
                            refresh++
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (busyFailure: LinuxEnvironmentBusyException) {
                            executorError = executorFailureMessage(busyFailure)
                            refresh++
                        } catch (failure: Exception) {
                            val needsMigration = failure is IllegalArgumentException &&
                                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                                    LinuxEnvironmentManager.requiresHardlinkMigration(context, selected, targetChoice)
                                }
                            if (needsMigration) {
                                pendingMigrateExecutor = targetChoice
                            } else {
                                executorError = executorFailureMessage(failure)
                            }
                            refresh++
                        } finally {
                            savingExecutor = false
                        }
                    }
                }
            )
        }
        confirmation?.let { (distro, operation, identity) ->
            val title = when (operation) {
                LinuxMaintenanceOperation.RESET -> stringResource(R.string.linux_maintenance_reset)
                LinuxMaintenanceOperation.DELETE -> stringResource(R.string.linux_maintenance_delete)
                LinuxMaintenanceOperation.REPAIR -> stringResource(R.string.linux_maintenance_repair)
                LinuxMaintenanceOperation.RECOVER -> stringResource(R.string.linux_maintenance_recover)
                else -> stringResource(R.string.linux_independent_install)
            }
            val destructive = operation == LinuxMaintenanceOperation.RESET || operation == LinuxMaintenanceOperation.DELETE
            val message = stringResource(
                when {
                    destructive -> R.string.linux_maintenance_confirm_destructive
                    operation == LinuxMaintenanceOperation.RECOVER -> R.string.linux_maintenance_confirm_recovery
                    else -> R.string.linux_maintenance_confirm_safe
                }, distro.title)
            DsConfirmDialog(title = title, message = message, confirmLabel = title,
                dismissLabel = stringResource(R.string.accounts_ui_cancel), destructive = destructive,
                onConfirm = {
                    confirmation = null
                    LinuxEnvironmentManager.maintain(context, distro, operation, expectedIdentity = identity)
                }, onDismiss = { confirmation = null })
        }
    }
}

@Composable
private fun LinuxEnvironmentGuide(onDismiss: () -> Unit) {
    FeatureGuideDialog(title = stringResource(R.string.linux_guide_title), onDismiss = onDismiss) {
        FeatureGuideSection(stringResource(R.string.linux_guide_get_started),
            stringResource(R.string.linux_independent_detail),
            stringResource(R.string.linux_guide_install),
            stringResource(R.string.linux_guide_select))
        FeatureGuideSection(stringResource(R.string.linux_settings_system),
            stringResource(R.string.linux_guide_packages),
            stringResource(R.string.linux_system_package_boundary),
            stringResource(R.string.linux_system_observation_boundary),
            stringResource(R.string.linux_system_storage_boundary),
            stringResource(R.string.linux_system_paths_boundary))
        FeatureGuideSection(stringResource(R.string.linux_dns_title),
            stringResource(R.string.linux_guide_dns),
            stringResource(R.string.linux_dns_change_hint),
            stringResource(R.string.linux_dns_probe_boundary))
        FeatureGuideSection(stringResource(R.string.linux_settings_maintenance),
            stringResource(R.string.linux_guide_maintenance),
            stringResource(R.string.linux_backup_scope),
            stringResource(R.string.linux_backup_warning))
        FeatureGuideSection(stringResource(R.string.linux_settings_diagnostics),
            stringResource(R.string.linux_guide_diagnostics),
            stringResource(R.string.linux_tool_probe_boundary))
    }
}
