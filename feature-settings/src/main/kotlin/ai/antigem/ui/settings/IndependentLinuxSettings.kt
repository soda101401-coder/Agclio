package ai.antigem.ui.settings

import androidx.compose.foundation.layout.fillMaxWidth
import ai.antigem.ui.designsystem.DsAnchoredChoiceRow
import ai.antigem.ui.designsystem.DsEmptyStateKind
import ai.antigem.ui.designsystem.DsStatusTone
import androidx.compose.ui.Modifier

import ai.antigem.ui.designsystem.DsHintBanner

import ai.antigem.theme.AgclioDesign

import ai.antigem.core.resources.R
import ai.antigem.data.local.LinuxEnvironmentBusyException
import ai.antigem.data.local.LinuxEnvironmentManager
import ai.antigem.data.local.LinuxEnvironmentManager.ExecutorSwitchStage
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
import ai.antigem.data.local.LinuxInstallStatus
import ai.antigem.data.local.RuntimeEnvironmentType
import ai.antigem.ui.components.LinuxDistroBrandLogo
import ai.antigem.ui.settings.root.RootUbuntuActivity
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsEmptyState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import ai.antigem.ui.designsystem.DsGroupedCard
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
import ai.antigem.ui.designsystem.DsAdaptiveSlidingSelector
import ai.antigem.ui.designsystem.DsSlidingSelectorStyle
import ai.antigem.ui.designsystem.DsSegmentedContent

private enum class SwitchConfirmation { CONVERT, STOP, RECOVER }

private enum class LinuxDetailPage { OVERVIEW, NETWORK, BACKUP, MAINTENANCE }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun IndependentLinuxSettings(
    cardBg: Color,
    onOpenTerminal: () -> Unit
) {
    val context = LocalContext.current
    val states by LinuxEnvironmentManager.states.collectAsState()
    var detail by remember { mutableStateOf<LinuxTerminalRuntime?>(null) }
    val currentRuntime = RuntimeEnvironments.current(context)
    val currentDistro = RuntimeEnvironments.independentDistro(currentRuntime)
    val installed = remember(context, states, detail) {
        LinuxTerminalRuntime.entries.filter { LinuxEnvironmentManager.installedImage(context, it) != null }
    }
    val available = LinuxTerminalRuntime.entries.filterNot { it in installed }
    val canInstall = LinuxEnvironmentManager.canInstall()
    val installedLabel = stringResource(R.string.linux_catalog_installed)
    val currentLabel = stringResource(R.string.linux_catalog_current)
    val downloadLabel = stringResource(R.string.linux_independent_install)

    if (installed.isNotEmpty()) {
        Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
            DsSectionHeader(installedLabel)
            DsSettingsGroup(installed.size, containerColor = cardBg) { index ->
                val distro = installed[index]
                val execLabel = linuxExecutorShortLabel(LinuxEnvironmentManager.executorPreference(context, distro))
                val baseLabel = if (distro == currentDistro) "$currentLabel · $execLabel" else execLabel
                DsSettingsRow(
                    title = distro.title,
                    subtitle = linuxInstallLabel(states[distro], baseLabel),
                    leading = { LinuxDistroBrandLogo(distro.name) },
                    onClick = { detail = distro }
                )
            }
        }
    }
    if (available.isNotEmpty()) {
        Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
            DsSectionHeader(stringResource(R.string.linux_catalog_available))
            DsSettingsGroup(available.size, containerColor = cardBg) { index ->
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
                            onClick = {
                                LinuxEnvironmentManager.start(context, distro)
                                detail = distro
                            }) }
                    } else null,
                    onClick = { detail = distro }
                )
            }
        }
    }
    FixedTermuxTerminalSettings(cardBg, onOpenTerminal)
    DsSettingsGroup(1, containerColor = cardBg) {
        DsSettingsRow(
            title = stringResource(R.string.root_ubuntu_onboarding_title),
            subtitle = stringResource(R.string.root_ubuntu_onboarding_rooted_only),
            onClick = { RootUbuntuActivity.open(context) },
        )
    }
    detail?.let { distro ->
        SettingsSubPage(title = distro.title, onBack = { detail = null }) {
            IndependentLinuxDetail(cardBg, onOpenTerminal, distro, hasInstalledImage = distro in installed)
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
internal fun linuxExecutorShortLabel(choice: LinuxExecutorPreference): String = when (choice) {
    LinuxExecutorPreference.AUTO -> stringResource(R.string.settings_terminal_shell_auto)
    LinuxExecutorPreference.CREST -> "Crest"
    LinuxExecutorPreference.PROOT -> "PRoot"
    LinuxExecutorPreference.BURROW -> "Burrow"
    LinuxExecutorPreference.ROOT -> "Root"
}

/**
 * Reusable Linux executor selector supporting both:
 * - [compact] = true: single-card sliding selector embedded directly on the L1 Runtime screen (2-tap switch)
 * - [compact] = false: full 4-row radio group inside [IndependentLinuxDetail]
 */
@Composable
internal fun LinuxExecutorQuickSection(
    selected: LinuxTerminalRuntime,
    cardBg: Color,
    compact: Boolean = false,
    busy: Boolean = false,
    refreshKey: Int = 0,
    onStateChanged: (LinuxExecutorPreference, LinuxExecPolicy?, Boolean) -> Unit = { _, _, _ -> },
    onChanged: () -> Unit = {}
) {
    val context = LocalContext.current
    val states by LinuxEnvironmentManager.states.collectAsState()
    val selectedStatus = states[selected]
    val executorRevision by LinuxEnvironmentManager.executorChanges.collectAsState()
    val preference = remember(selected, executorRevision) {
        LinuxEnvironmentManager.executorPreference(context, selected)
    }
    var openPolicy by remember(selected) { mutableStateOf<LinuxExecPolicy?>(null) }
    val executorScope = rememberCoroutineScope()
    var savingExecutor by remember(selected) { mutableStateOf(false) }
    var switchStage by remember(selected) { mutableStateOf<ExecutorSwitchStage?>(null) }
    var checkingPolicy by remember(selected) { mutableStateOf(false) }
    var executorError by remember(selected) { mutableStateOf<String?>(null) }
    var pendingSwitch by remember(selected) { mutableStateOf<Pair<LinuxExecutorPreference, SwitchConfirmation>?>(null) }
    var retryTarget by remember(selected) { mutableStateOf<LinuxExecutorPreference?>(null) }
    var localRefresh by remember(selected) { mutableStateOf(0) }

    fun executorFailureMessage(failure: Exception): String? = when (failure) {
        is LinuxEnvironmentUnconfirmedException -> context.getString(R.string.linux_executor_cleanup_unconfirmed)
        is LinuxEnvironmentBusyException -> context.getString(R.string.linux_executor_busy_after_release)
        else -> failure.message
    }

    LaunchedEffect(selected, selectedStatus, preference, refreshKey, localRefresh) {
        openPolicy = null
        if (LinuxEnvironmentManager.installed(context, selected)) {
            checkingPolicy = true
            try {
                openPolicy = withTimeout(8_000L) {
                    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                        LinuxEnvironmentManager.configuredExecutorPolicy(context, selected)
                    }
                }
            } catch (_: TimeoutCancellationException) {
                executorError = context.getString(R.string.linux_inspect_executor_timeout)
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) { executorError = failure.message }
            finally { checkingPolicy = false }
        }
    }

    LaunchedEffect(preference, openPolicy, savingExecutor) {
        onStateChanged(preference, openPolicy, savingExecutor)
    }

    fun requestSwitch(choice: LinuxExecutorPreference) {
        if (choice == preference || savingExecutor || busy) return
        val available = LinuxEnvironmentManager.canSelectExecutor(context, selected, choice)
        val requiresMigration = !available && LinuxEnvironmentManager.requiresHardlinkMigration(context, selected, choice)
        if (!available && !requiresMigration) return
        retryTarget = null
        executorError = null
        if (requiresMigration) {
            pendingSwitch = choice to SwitchConfirmation.CONVERT
        } else {
            savingExecutor = true
            executorScope.launch {
                try {
                    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                        LinuxEnvironmentManager.setExecutorPreference(context, selected, choice)
                    }
                    openPolicy = null
                    localRefresh++
                    onChanged()
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (_: LinuxEnvironmentBusyException) {
                    pendingSwitch = choice to SwitchConfirmation.STOP
                } catch (_: LinuxEnvironmentUnconfirmedException) {
                    pendingSwitch = choice to SwitchConfirmation.RECOVER
                } catch (failure: Exception) {
                    val needsMigration = failure is IllegalArgumentException &&
                        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                            LinuxEnvironmentManager.requiresHardlinkMigration(context, selected, choice)
                        }
                    if (needsMigration) {
                        pendingSwitch = choice to SwitchConfirmation.CONVERT
                    } else {
                        executorError = executorFailureMessage(failure)
                    }
                    localRefresh++
                } finally {
                    savingExecutor = false
                }
            }
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
    DsSectionHeader(
        if (compact) "${stringResource(R.string.linux_executor_title)} · ${selected.title}"
        else stringResource(R.string.linux_executor_title)
    )
    if (compact) {
        val options = LinuxExecutorPreference.entries.map { choice ->
            DsSegmentOption(choice, linuxExecutorShortLabel(choice))
        }
        val statusText = when {
            preference == LinuxExecutorPreference.AUTO && openPolicy != null ->
                stringResource(
                    R.string.linux_executor_auto_resolved,
                    when (openPolicy) {
                        LinuxExecPolicy.KERNEL_EXEC -> "PRoot"
                        LinuxExecPolicy.BURROW -> stringResource(R.string.linux_executor_burrow_experimental)
                        LinuxExecPolicy.ROOT -> stringResource(R.string.linux_executor_root_title)
                        else -> "Crest"
                    }
                )
            preference == LinuxExecutorPreference.AUTO -> stringResource(R.string.linux_executor_auto_description)
            preference == LinuxExecutorPreference.BURROW -> stringResource(R.string.linux_executor_burrow_limitations)
            preference == LinuxExecutorPreference.ROOT -> stringResource(R.string.linux_executor_root_description)
            else -> stringResource(R.string.linux_executor_explicit_description)
        }
        DsGroupedCard(containerColor = cardBg) {
            Column(
                modifier = Modifier.fillMaxWidth().padding(AgclioDesign.spacing.md),
                verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
            ) {
                DsAdaptiveSlidingSelector(
                    options = options,
                    selected = preference,
                    onSelect = { requestSwitch(it) },
                    style = DsSlidingSelectorStyle.HighContrast,
                    modifier = Modifier.fillMaxWidth()
                )
                Text(
                    text = statusText,
                    style = AgclioDesign.typography.rowSubtitle,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    } else {
        val choiceOptions = LinuxExecutorPreference.entries.map { choice ->
            val packaged = LinuxEnvironmentManager.canExecute(context, choice)
            val available = LinuxEnvironmentManager.canSelectExecutor(context, selected, choice)
            val requiresMigration = !available && LinuxEnvironmentManager.requiresHardlinkMigration(context, selected, choice)
            val title = when (choice) {
                LinuxExecutorPreference.AUTO -> stringResource(R.string.settings_terminal_shell_auto)
                LinuxExecutorPreference.CREST -> "Crest"
                LinuxExecutorPreference.PROOT -> "PRoot"
                LinuxExecutorPreference.BURROW -> stringResource(R.string.linux_executor_burrow_experimental)
                LinuxExecutorPreference.ROOT -> stringResource(R.string.linux_executor_root_title)
            }
            DsSegmentOption(
                value = choice,
                label = title,
                enabled = (available || requiresMigration) && !busy && !savingExecutor
            )
        }
        val selectedPackaged = LinuxEnvironmentManager.canExecute(context, preference)
        val selectedAvailable = LinuxEnvironmentManager.canSelectExecutor(context, selected, preference)
        val selectedRequiresMigration = !selectedAvailable && LinuxEnvironmentManager.requiresHardlinkMigration(context, selected, preference)
        val selectedSubtitle = when {
            !selectedPackaged -> stringResource(R.string.linux_executor_not_available)
            selectedRequiresMigration -> stringResource(R.string.linux_executor_migration_hint)
            !selectedAvailable -> stringResource(R.string.linux_executor_format_incompatible)
            preference == LinuxExecutorPreference.AUTO -> if (openPolicy != null)
                stringResource(
                    R.string.linux_executor_auto_resolved,
                    when (openPolicy) {
                        LinuxExecPolicy.KERNEL_EXEC -> "PRoot"
                        LinuxExecPolicy.BURROW -> stringResource(R.string.linux_executor_burrow_experimental)
                        LinuxExecPolicy.ROOT -> stringResource(R.string.linux_executor_root_title)
                        else -> "Crest"
                    }
                )
            else stringResource(R.string.linux_executor_auto_description)
            preference == LinuxExecutorPreference.BURROW -> stringResource(R.string.linux_executor_burrow_limitations)
            preference == LinuxExecutorPreference.ROOT -> stringResource(R.string.linux_executor_root_description)
            else -> stringResource(R.string.linux_executor_explicit_description)
        }
        DsGroupedCard(containerColor = cardBg) {
            Column(modifier = Modifier.fillMaxWidth()) {
                DsAnchoredChoiceRow(
                    title = stringResource(R.string.linux_executor_title),
                    options = choiceOptions,
                    selected = preference,
                    onSelect = { requestSwitch(it) }
                )
                Text(
                    text = selectedSubtitle,
                    style = AgclioDesign.typography.rowSubtitle,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(
                        start = AgclioDesign.spacing.lg,
                        end = AgclioDesign.spacing.lg,
                        bottom = AgclioDesign.spacing.md
                    )
                )
            }
        }
    }
    }
    if (savingExecutor || checkingPolicy) {
        val label = when {
            !savingExecutor -> R.string.linux_executor_checking
            switchStage == ExecutorSwitchStage.RELEASING -> R.string.linux_executor_releasing
            switchStage == ExecutorSwitchStage.WAITING -> R.string.linux_executor_waiting
            switchStage == ExecutorSwitchStage.RECOVERING -> R.string.linux_executor_recovering
            switchStage == ExecutorSwitchStage.CONVERTING -> R.string.linux_executor_converting
            else -> R.string.linux_executor_switching
        }
        ai.antigem.ui.designsystem.DsIndeterminateProgress(stringResource(label))
    }
    executorError?.let { message ->
        val target = retryTarget?.takeUnless { busy || savingExecutor || it == preference }
        DsHintBanner(text = message, tone = DsStatusTone.WARNING,
            actionLabel = if (target != null) stringResource(R.string.shared_tools_retry) else null,
            onAction = if (target != null) ({ requestSwitch(target) }) else null)
    }

    pendingSwitch?.let { (targetChoice, reason) ->
        val (title, message, confirm) = when (reason) {
            SwitchConfirmation.CONVERT -> Triple(R.string.linux_executor_migration_title,
                R.string.linux_executor_migration_message, R.string.linux_executor_migration_confirm)
            SwitchConfirmation.STOP -> Triple(R.string.linux_executor_in_use_title,
                R.string.linux_executor_in_use_message, R.string.linux_executor_stop_confirm)
            SwitchConfirmation.RECOVER -> Triple(R.string.linux_executor_recover_title,
                R.string.linux_executor_recover_message, R.string.linux_executor_recover_confirm)
        }
        DsConfirmDialog(
            title = stringResource(title),
            message = stringResource(message, selected.title, linuxExecutorShortLabel(targetChoice)),
            confirmLabel = stringResource(confirm),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            onDismiss = { pendingSwitch = null },
            onConfirm = {
                pendingSwitch = null
                if (busy || savingExecutor || targetChoice == preference) return@DsConfirmDialog
                savingExecutor = true
                executorError = null
                executorScope.launch {
                    try {
                        LinuxEnvironmentManager.releaseAndSetExecutorPreference(
                            context = context,
                            distro = selected,
                            preference = targetChoice,
                            migrateHardlinks = true,
                            onStage = { switchStage = it },
                        )
                        openPolicy = null
                        localRefresh++
                        onChanged()
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        executorError = executorFailureMessage(failure)
                        retryTarget = targetChoice
                        localRefresh++
                    } finally {
                        switchStage = null
                        savingExecutor = false
                    }
                }
            }
        )
    }
}

@Composable
private fun IndependentLinuxDetail(
    cardBg: Color,
    onOpenTerminal: () -> Unit,
    selected: LinuxTerminalRuntime,
    hasInstalledImage: Boolean
) {
    val context = LocalContext.current
    val states by LinuxEnvironmentManager.states.collectAsState()
    var preference by remember(selected) {
        mutableStateOf(LinuxEnvironmentManager.executorPreference(context, selected))
    }
    var openPolicy by remember(selected) { mutableStateOf<LinuxExecPolicy?>(null) }
    val supported = LinuxEnvironmentManager.canExecute(context, preference)
    var savingExecutor by remember(selected) { mutableStateOf(false) }
    val canInstall = LinuxEnvironmentManager.canInstall()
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
            } catch (_: TimeoutCancellationException) {
                report = null
                diagnosticError = context.getString(R.string.linux_inspect_environment_timeout)
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) {
                report = null
                diagnosticError = error.message ?: context.getString(R.string.linux_inspect_environment_failed)
            }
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
            DsSegmentOption(LinuxDetailPage.OVERVIEW, stringResource(R.string.linux_detail_tab_overview)),
            DsSegmentOption(LinuxDetailPage.NETWORK, stringResource(R.string.linux_detail_tab_network)),
            DsSegmentOption(LinuxDetailPage.BACKUP, stringResource(R.string.linux_detail_tab_backup)),
            DsSegmentOption(LinuxDetailPage.MAINTENANCE, stringResource(R.string.linux_detail_tab_maintenance))
        )
        DsAdaptiveSlidingSelector(
            options = tabOptions,
            selected = page,
            onSelect = { if (!backupBusy) page = it },
            style = DsSlidingSelectorStyle.HighContrast,
            modifier = Modifier.fillMaxWidth()
        )
        val inspected = report?.takeIf { it.first == selected }?.second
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
        } ?: stringResource(
            if (diagnosticError == null) R.string.linux_settings_reading else R.string.linux_inspect_environment_failed
        )
        val statusLabel = linuxInstallLabel(selectedStatus, status)
        val installFailed = selectedStatus?.phase == LinuxInstallPhase.FAILED
        val busy = selectedStatus?.phase?.busy == true || backupBusy
        val idle = inspected?.admission == "IDLE" && !busy
        val installed = inspected?.installedImage != null
        val interrupted = inspected?.state == "INTERRUPTED"
        val canRequestInstall = canInstall && !hasInstalledImage &&
            (inspected == null || idle && inspected.state == "NOT_INSTALLED")
        val actions = mutableListOf<Triple<String, androidx.compose.ui.graphics.vector.ImageVector, () -> Unit>>()
        val maintenance = mutableListOf<Pair<String, LinuxMaintenanceOperation>>()
        run {
            if (busy) {
                if (selectedStatus?.phase?.cancellable == true)
                    actions.add(Triple(stringResource(R.string.linux_maintenance_cancel), DsRoundedIcons.Stop) { LinuxEnvironmentManager.cancel(selected) })
            } else if (idle && interrupted || !busy && inspected?.admission == "UNCONFIRMED") {
                actions.add(Triple(stringResource(R.string.linux_maintenance_recover), DsRoundedIcons.Refresh) { confirmation = Triple(selected, LinuxMaintenanceOperation.RECOVER, null) })
            } else if (canRequestInstall) {
                val label = if (installFailed) R.string.shared_tools_retry else R.string.linux_independent_install
                actions.add(Triple(stringResource(label), DsRoundedIcons.Download) { LinuxEnvironmentManager.start(context, selected) })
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
        DsSegmentedContent(
            selected = page,
            indexOf = { it.ordinal },
            modifier = Modifier.fillMaxWidth(),
            label = "independent_linux_detail_page"
        ) { activePage ->
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xl)
            ) {
        if (activePage == LinuxDetailPage.OVERVIEW) {
            if (!supported) DsHintBanner(text = stringResource(R.string.linux_independent_unavailable), tone = DsStatusTone.WARNING)
            diagnosticError?.let {
                DsHintBanner(
                    text = it,
                    tone = DsStatusTone.WARNING,
                    actionLabel = stringResource(R.string.shared_tools_retry),
                    onAction = { refresh++ }
                )
            }
            if (installFailed) {
                DsHintBanner(text = statusLabel, tone = DsStatusTone.DANGER)
            }
            if (selectedStatus?.phase?.busy == true) {
                if (selectedStatus.phase == LinuxInstallPhase.DOWNLOADING && selectedStatus.percent > 0) {
                    ai.antigem.ui.designsystem.DsProgress(
                        progress = (selectedStatus.percent / 100f).coerceIn(0f, 1f),
                        label = statusLabel
                    )
                } else {
                    ai.antigem.ui.designsystem.DsIndeterminateProgress(statusLabel)
                }
            }
            inspected?.detail?.let { DsHintBanner(text = it, tone = DsStatusTone.WARNING) }
            if (diagnosticError == null && !busy && !installed &&
                (inspected == null || inspected.state == "NOT_INSTALLED") && actions.isEmpty()
            ) {
                DsSettingsGroup(1, containerColor = cardBg) {
                    DsSettingsRow(title = stringResource(R.string.linux_independent_install),
                        subtitle = if (!canInstall) stringResource(R.string.linux_catalog_unsupported)
                            else if (installFailed) status else statusLabel,
                        icon = DsRoundedIcons.Download, enabled = false)
                }
            }
            if (actions.isNotEmpty()) DsSettingsGroup(actions.size, containerColor = cardBg) { index ->
                val action = actions[index]
                DsSettingsRow(title = action.first, icon = action.second, onClick = action.third)
            }
            if (canRequestInstall) {
                var imageSourcePref by remember(context, selected) {
                    mutableStateOf(LinuxEnvironmentManager.imageSourcePreference(context))
                }
                LinuxImageSourceSelectorCard(
                    distro = selected,
                    selected = imageSourcePref,
                    enabled = !busy,
                    onImportLocalArchive = { distro, uri ->
                        LinuxEnvironmentManager.importLocalArchive(context, distro, uri)
                    },
                    onSelect = { pref ->
                        imageSourcePref = pref
                        LinuxEnvironmentManager.setImageSourcePreference(context, pref)
                    },
                )
            }
            LinuxExecutorQuickSection(
                selected = selected,
                cardBg = cardBg,
                compact = false,
                busy = busy,
                refreshKey = refresh,
                onStateChanged = { pref, policy, saving ->
                    preference = pref
                    openPolicy = policy
                    savingExecutor = saving
                },
                onChanged = { refresh++ }
            )
            Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
                DsSectionHeader(stringResource(R.string.linux_settings_system))
                LinuxSystemManagementSettings(cardBg, selected, openPolicy,
                    enabled = installed && !busy && !interrupted && !savingExecutor, onOpenTerminal = onOpenTerminal,
                    onOpenNetwork = { page = LinuxDetailPage.NETWORK })
            }
            FeatureGuideRow(title = stringResource(R.string.linux_guide_title),
                subtitle = stringResource(R.string.linux_guide_subtitle), onClick = { showGuide = true })
            if (showGuide) LinuxEnvironmentGuide(onDismiss = { showGuide = false })
        }
        if (activePage == LinuxDetailPage.NETWORK) {
            IndependentLinuxNetworkSettings(cardBg, selected)
        }
        if (activePage == LinuxDetailPage.BACKUP) {
            LinuxEnvironmentBackupSettings(cardBg, selected, inspected,
                maintenanceBusy = selectedStatus?.phase?.busy == true,
                onBusyChanged = { active -> backupBusy = active; if (!active) refresh++ })
        }
        if (activePage == LinuxDetailPage.MAINTENANCE) {
            Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
                DsSectionHeader(stringResource(R.string.linux_settings_repair_reset))
                if (maintenance.isEmpty()) DsEmptyState(icon = DsRoundedIcons.Settings, title = statusLabel, kind = DsEmptyStateKind.INLINE)
                else DsSettingsGroup(maintenance.size, containerColor = cardBg) { index ->
                    val (label, operation) = maintenance[index]
                    DsSettingsRow(title = label,
                        icon = if (operation == LinuxMaintenanceOperation.DELETE) DsRoundedIcons.Delete else DsRoundedIcons.Refresh,
                        destructive = operation == LinuxMaintenanceOperation.RESET || operation == LinuxMaintenanceOperation.DELETE,
                        onClick = { confirmation = Triple(selected, operation, inspected?.identity) })
                }
            }
            Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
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
                    style = AgclioDesign.typography.rowSubtitle)
                (ticketDiagnostics ?: info.tickets).forEach { Text(it, style = AgclioDesign.typography.rowSubtitle) }
            }
            if (targets.isNotEmpty()) {
                Text(stringResource(R.string.linux_tool_probe_title),
                    style = AgclioDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.onSurfaceVariant)
                DsSettingsGroup(targets.size, containerColor = cardBg) { index ->
                    val target = targets[index]
                    val (distro, policy) = target
                    val backend = when (policy) {
                        LinuxExecPolicy.KERNEL_EXEC -> "PRoot"
                        LinuxExecPolicy.BURROW -> stringResource(R.string.linux_executor_burrow_experimental)
                        LinuxExecPolicy.ROOT -> stringResource(R.string.linux_executor_root_title)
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
                        LinuxExecPolicy.ROOT -> stringResource(R.string.linux_executor_root_title)
                        LinuxExecPolicy.DEFAULT -> "Crest"
                    }
                    Text("${target.first.title} · $backend",
                        style = AgclioDesign.typography.rowSubtitle)
                    Text(stringResource(if (report.complete) R.string.linux_tool_probe_complete else R.string.linux_tool_probe_incomplete),
                        style = AgclioDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    report.checks.forEach { (name, result) ->
                        val label = stringResource(when (result) {
                            ToolProbeState.PASSED -> R.string.linux_tool_probe_passed
                            ToolProbeState.FAILED -> R.string.linux_tool_probe_failed
                            ToolProbeState.MISSING -> R.string.linux_tool_probe_missing
                            ToolProbeState.PRESENT -> R.string.linux_tool_probe_present
                            ToolProbeState.SKIPPED -> R.string.linux_tool_probe_skipped
                            ToolProbeState.UNKNOWN -> R.string.linux_tool_probe_unknown
                        })
                        Text("$name · $label", style = AgclioDesign.typography.rowSubtitle,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
            }
        }
            }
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
