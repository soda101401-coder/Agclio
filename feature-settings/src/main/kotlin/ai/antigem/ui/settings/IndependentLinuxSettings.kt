package ai.antigem.ui.settings

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.selection.selectable
import androidx.compose.ui.Alignment
import androidx.compose.ui.semantics.Role
import androidx.compose.material3.Icon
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
import ai.antigem.navigation.AppRoute
import ai.antigem.navigation.LocalAppNavigator
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsSectionHeader
import ai.antigem.data.local.LinuxInstallStatus
import ai.antigem.data.local.RuntimeEnvironmentType
import ai.antigem.ui.components.LinuxDistroBrandLogo
import ai.antigem.data.local.RootAccessManager
import ai.antigem.data.local.RootAccessState
import ai.antigem.data.local.RootDiagnosticReport
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsButtonSize
import android.content.ClipData
import android.content.ClipboardManager
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsEmptyState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsInsetDivider
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.lifecycle.compose.collectAsStateWithLifecycle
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
    onOpenTerminal: () -> Unit,
    selectedDistro: LinuxTerminalRuntime?,
    selectionEnabled: Boolean,
    onSelect: (LinuxTerminalRuntime) -> Unit,
    compactFirstInstall: Boolean = false,
) {
    val context = LocalContext.current
    val states by LinuxEnvironmentManager.states.collectAsStateWithLifecycle()
    var detail by remember { mutableStateOf<LinuxTerminalRuntime?>(null) }
    val currentRuntime = RuntimeEnvironments.current(context)
    val currentDistro = RuntimeEnvironments.independentDistro(currentRuntime)
    val installed = remember(context, states, detail) {
        LinuxTerminalRuntime.entries.filter { LinuxEnvironmentManager.installedImage(context, it) != null }
    }
    val allAvailable = runtimeCatalogChoices(currentDistro ?: LinuxTerminalRuntime.DEBIAN).filterNot { it in installed }
    val available = if (compactFirstInstall && installed.isEmpty()) {
        listOfNotNull(allAvailable.firstOrNull { it == selectedDistro } ?: allAvailable.firstOrNull())
    } else allAvailable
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
                val baseLabel = when {
                    distro == currentDistro -> "$currentLabel · $execLabel"
                    distro == selectedDistro -> stringResource(R.string.agclio_server_form_runtime_pending, execLabel)
                    else -> execLabel
                }
                DsSettingsRow(
                    title = distro.title,
                    subtitle = linuxInstallLabel(states[distro], baseLabel),
                    leading = { LinuxDistroBrandLogo(distro.name) },
                    modifier = Modifier.selectable(selected = distro == selectedDistro,
                        enabled = selectionEnabled && RuntimeEnvironments.independentLinux(context, distro).supportsStdio,
                        role = Role.RadioButton, onClick = { onSelect(distro) }),
                    trailing = {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            if (distro == selectedDistro) Icon(DsRoundedIcons.Check, null)
                            DsIconButton(icon = DsRoundedIcons.Settings, label = stringResource(R.string.agent_management_runtime_details),
                                onClick = { detail = distro })
                        }
                    }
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
                    onClick = {
                        if (compactFirstInstall && canInstall && !busy) LinuxEnvironmentManager.start(context, distro)
                        detail = distro
                    }
                )
            }
        }
    }
    if (!compactFirstInstall) {
        RootFullAccessCard(
            cardBg = cardBg,
            targetDistro = selectedDistro?.takeIf { it in installed } ?: currentDistro?.takeIf { it in installed } ?: installed.firstOrNull(),
        )
        FixedTermuxTerminalSettings(cardBg, onOpenTerminal)
    }
    detail?.let { distro ->
        val navigator = LocalAppNavigator.current
        SettingsSubPage(title = distro.title, onBack = { detail = null }) {
            IndependentLinuxDetail(
                cardBg = cardBg,
                onOpenTerminal = {
                    detail = null
                    onOpenTerminal()
                },
                selected = distro,
                hasInstalledImage = distro in installed,
                onOpenFiles = {
                    detail = null
                    navigator.navigateTo(AppRoute.Files)
                },
            )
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

/** Executor changes belong to the selected distribution's own detail page. */
@Composable
internal fun LinuxExecutorSection(
    selected: LinuxTerminalRuntime,
    cardBg: Color,
    busy: Boolean = false,
    refreshKey: Int = 0,
    onStateChanged: (LinuxExecutorPreference, LinuxExecPolicy?, Boolean) -> Unit = { _, _, _ -> },
    onChanged: () -> Unit = {}
) {
    val context = LocalContext.current
    val states by LinuxEnvironmentManager.states.collectAsStateWithLifecycle()
    val selectedStatus = states[selected]
    val executorRevision by LinuxEnvironmentManager.executorChanges.collectAsStateWithLifecycle()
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
        DsSectionHeader(stringResource(R.string.linux_executor_title))
        val choiceOptions = LinuxExecutorPreference.entries.map { choice ->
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
    if (savingExecutor || checkingPolicy) {
        val label = when {
            !savingExecutor -> R.string.linux_executor_checking
            switchStage == ExecutorSwitchStage.RELEASING -> R.string.linux_executor_releasing
            switchStage == ExecutorSwitchStage.WAITING -> R.string.linux_executor_waiting
            switchStage == ExecutorSwitchStage.RECOVERING -> R.string.linux_executor_recovering
            switchStage == ExecutorSwitchStage.CONVERTING -> R.string.linux_executor_converting
            else -> R.string.linux_executor_switching
        }
        ai.antigem.ui.designsystem.DsLoadingRow(stringResource(label))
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
    hasInstalledImage: Boolean,
    onOpenFiles: () -> Unit,
) {
    val context = LocalContext.current
    val states by LinuxEnvironmentManager.states.collectAsStateWithLifecycle()
    var preference by remember(selected) {
        mutableStateOf(LinuxEnvironmentManager.executorPreference(context, selected))
    }
    var openPolicy by remember(selected) { mutableStateOf<LinuxExecPolicy?>(null) }
    val supported = LinuxEnvironmentManager.canExecute(context, preference)
    var savingExecutor by remember(selected) { mutableStateOf(false) }
    val canInstall = LinuxEnvironmentManager.canInstall()
    var page by remember(selected) { mutableStateOf(LinuxDetailPage.OVERVIEW) }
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
            if (busy) return@run
            if (idle && interrupted || inspected?.admission == "UNCONFIRMED") {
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
            if (selectedStatus?.phase?.busy == true || actions.isNotEmpty()) {
                DsGroupedCard(containerColor = cardBg) {
                    if (selectedStatus?.phase?.busy == true) {
                        Box(
                            Modifier
                                .fillMaxWidth()
                                .padding(horizontal = AgclioDesign.spacing.lg, vertical = AgclioDesign.spacing.md)
                        ) {
                            ComponentTransferProgress(
                                label = statusLabel,
                                downloaded = if (selectedStatus.phase == LinuxInstallPhase.DOWNLOADING) selectedStatus.downloadedBytes else null,
                                total = if (selectedStatus.phase == LinuxInstallPhase.DOWNLOADING) selectedStatus.totalBytes else null,
                                progress = if (selectedStatus.phase == LinuxInstallPhase.DOWNLOADING && selectedStatus.percent > 0) {
                                    (selectedStatus.percent / 100f).coerceIn(0f, 1f)
                                } else null,
                                processingLabel = if (selectedStatus.phase != LinuxInstallPhase.DOWNLOADING) statusLabel else null
                            )
                        }
                        if (actions.isNotEmpty()) DsHairlineDivider()
                    }
                    actions.forEachIndexed { index, action ->
                        if (index > 0) DsInsetDivider()
                        DsSettingsRow(title = action.first, icon = action.second, onClick = action.third)
                    }
                }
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
            LinuxExecutorSection(
                selected = selected,
                cardBg = cardBg,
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
                    onOpenFiles = onOpenFiles, onOpenNetwork = { page = LinuxDetailPage.NETWORK })
            }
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
            IndependentLinuxDiagnostics(
                cardBg = cardBg,
                selected = selected,
                busy = selectedStatus?.phase?.busy == true,
                report = inspected,
                ticketDiagnostics = ticketDiagnostics
            )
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

/** One stable inventory order for both installed and downloadable environments. */
internal fun runtimeCatalogChoices(preferred: LinuxTerminalRuntime): List<LinuxTerminalRuntime> {
    val standard = listOf(LinuxTerminalRuntime.DEBIAN, LinuxTerminalRuntime.UBUNTU)
    val others = LinuxTerminalRuntime.entries.filterNot { it in standard }
    return if (preferred in standard) standard + others else listOf(preferred) + standard + (others - preferred)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RootFullAccessCard(
    cardBg: Color,
    targetDistro: LinuxTerminalRuntime?,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val executorRevision by LinuxEnvironmentManager.executorChanges.collectAsStateWithLifecycle()
    val targetPreference = remember(targetDistro, executorRevision) {
        targetDistro?.let { LinuxEnvironmentManager.executorPreference(context, it) }
    }
    val targetIsRoot = targetDistro != null && targetPreference == LinuxExecutorPreference.ROOT

    var checking by remember { mutableStateOf(false) }
    var switching by remember { mutableStateOf(false) }
    var applyingPpk by remember { mutableStateOf(false) }
    var report by remember { mutableStateOf<RootDiagnosticReport?>(null) }
    var feedback by remember { mutableStateOf<Pair<String, DsStatusTone>?>(null) }
    var confirmEnable by remember { mutableStateOf(false) }

    val statusText = when {
        targetIsRoot && targetDistro != null -> stringResource(R.string.linux_root_mode_status_enabled, targetDistro.title)
        report?.isGrantedFull == true -> stringResource(R.string.linux_root_mode_status_ready)
        else -> stringResource(R.string.linux_root_mode_status_idle)
    }

    Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
        DsSectionHeader(stringResource(R.string.linux_root_mode_section_title))
        DsGroupedCard(containerColor = cardBg) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = AgclioDesign.spacing.lg, vertical = AgclioDesign.spacing.md),
                verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
            ) {
                Text(
                    text = statusText,
                    style = AgclioDesign.typography.rowTitle,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = stringResource(R.string.linux_root_mode_manager_hint),
                    style = AgclioDesign.typography.rowSubtitle,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
                    verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
                ) {
                    DsButton(
                        text = stringResource(
                            if (report == null) R.string.linux_root_mode_check_action
                            else R.string.linux_root_mode_recheck_action
                        ),
                        onClick = {
                            if (checking || switching) return@DsButton
                            checking = true
                            feedback = null
                            scope.launch {
                                try {
                                    val result = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                                        RootAccessManager.probeRoot(context)
                                    }
                                    report = result
                                    feedback = when (result.state) {
                                        RootAccessState.GRANTED_FULL -> {
                                            val summary = listOfNotNull(
                                                "uid=0",
                                                result.managerHint,
                                                result.selinuxMode,
                                                if (result.globalMountNs == true) "global-ns" else null,
                                            ).joinToString(" · ")
                                            summary to DsStatusTone.SUCCESS
                                        }
                                        RootAccessState.GRANTED_RESTRICTED -> {
                                            context.getString(
                                                R.string.linux_root_mode_restricted_hint,
                                                result.errorDetail ?: "restricted",
                                            ) to DsStatusTone.WARNING
                                        }
                                        RootAccessState.NOT_GRANTED_OR_HIDDEN -> {
                                            context.getString(R.string.linux_root_mode_not_granted_hint) to DsStatusTone.WARNING
                                        }
                                        RootAccessState.UNAVAILABLE -> {
                                            (result.errorDetail ?: context.getString(R.string.linux_executor_not_available)) to DsStatusTone.WARNING
                                        }
                                    }
                                } finally {
                                    checking = false
                                }
                            }
                        },
                        kind = if (report?.isGrantedFull == true) DsButtonKind.SECONDARY else DsButtonKind.PRIMARY,
                        size = DsButtonSize.COMPACT,
                        loading = checking,
                        enabled = !switching && !applyingPpk,
                    )

                    if (report?.isGrantedFull == true && targetDistro != null && !targetIsRoot) {
                        DsButton(
                            text = stringResource(R.string.linux_root_mode_enable_action, targetDistro.title),
                            onClick = { confirmEnable = true },
                            kind = DsButtonKind.PRIMARY,
                            size = DsButtonSize.COMPACT,
                            loading = switching,
                            enabled = !checking && !applyingPpk,
                        )
                    }

                    if (report?.isGrantedFull == true) {
                        DsButton(
                            text = stringResource(R.string.linux_root_mode_disable_ppk),
                            onClick = {
                                if (applyingPpk || checking || switching) return@DsButton
                                applyingPpk = true
                                scope.launch {
                                    try {
                                        val res = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                                            RootAccessManager.disablePhantomProcessKiller()
                                        }
                                        feedback = if (res.isSuccess) {
                                            context.getString(R.string.linux_root_mode_ppk_done) to DsStatusTone.SUCCESS
                                        } else {
                                            (res.exceptionOrNull()?.message ?: "PPK update failed") to DsStatusTone.WARNING
                                        }
                                    } finally {
                                        applyingPpk = false
                                    }
                                }
                            },
                            kind = DsButtonKind.SECONDARY,
                            size = DsButtonSize.COMPACT,
                            loading = applyingPpk,
                            enabled = !checking && !switching,
                        )
                    }

                    report?.let { currentReport ->
                        DsButton(
                            text = stringResource(R.string.linux_root_mode_copy_report),
                            onClick = {
                                val cm = context.getSystemService(ClipboardManager::class.java)
                                cm?.setPrimaryClip(ClipData.newPlainText("Agclio Root Diagnostics", currentReport.toCopyableReport()))
                                feedback = context.getString(R.string.linux_root_mode_copied_report) to DsStatusTone.NEUTRAL
                            },
                            kind = DsButtonKind.SECONDARY,
                            size = DsButtonSize.COMPACT,
                            enabled = !checking && !switching,
                        )
                    }
                }
            }
        }

        if (checking) {
            ai.antigem.ui.designsystem.DsLoadingRow(stringResource(R.string.linux_root_mode_checking))
        } else if (switching) {
            ai.antigem.ui.designsystem.DsLoadingRow(stringResource(R.string.linux_executor_switching))
        }

        feedback?.let { (message, tone) ->
            DsHintBanner(text = message, tone = tone)
        }

        if (report?.isGrantedFull == true && targetDistro == null) {
            DsHintBanner(
                text = stringResource(R.string.linux_root_mode_install_distro_first),
                tone = DsStatusTone.NEUTRAL,
            )
        }
    }

    if (confirmEnable && targetDistro != null) {
        DsConfirmDialog(
            title = stringResource(R.string.linux_root_mode_confirm_title),
            message = stringResource(R.string.linux_root_mode_confirm_message, targetDistro.title),
            confirmLabel = stringResource(R.string.linux_root_mode_confirm_action),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            onDismiss = { confirmEnable = false },
            onConfirm = {
                confirmEnable = false
                if (switching) return@DsConfirmDialog
                switching = true
                feedback = null
                scope.launch {
                    try {
                        LinuxEnvironmentManager.releaseAndSetExecutorPreference(
                            context = context,
                            distro = targetDistro,
                            preference = LinuxExecutorPreference.ROOT,
                            migrateHardlinks = true,
                        )
                        feedback = context.getString(R.string.linux_root_mode_status_enabled, targetDistro.title) to DsStatusTone.SUCCESS
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        feedback = (failure.message ?: context.getString(R.string.linux_executor_cleanup_unconfirmed)) to DsStatusTone.WARNING
                    } finally {
                        switching = false
                    }
                }
            },
        )
    }
}
