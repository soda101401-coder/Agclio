package com.agclio.ui.settings

import com.agclio.ui.components.copyPlainTextToClipboard

import com.agclio.core.resources.R
import com.agclio.data.automation.AndroidAutomation
import com.agclio.data.local.LinuxEnvironmentManager
import com.agclio.data.local.LinuxExecPolicy
import com.agclio.data.local.LinuxExecutorPreference
import com.agclio.data.local.LinuxTerminalRuntime
import com.agclio.data.local.RootAccessManager
import com.agclio.data.local.RootAccessState
import com.agclio.data.local.RootDiagnosticReport
import com.agclio.data.local.RuntimeEnvironments
import com.agclio.theme.AgclioDesign
import com.agclio.theme.QuotaGreen
import com.agclio.ui.designsystem.DsButton
import com.agclio.ui.designsystem.DsButtonKind
import com.agclio.ui.designsystem.DsButtonSize
import com.agclio.ui.designsystem.DsGroupedCard
import com.agclio.ui.designsystem.DsHintBanner
import com.agclio.ui.designsystem.DsLoadingRow
import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.ui.designsystem.DsSectionHeader
import com.agclio.ui.designsystem.DsSettingsGroup
import com.agclio.ui.designsystem.DsSettingsRow
import com.agclio.ui.designsystem.DsSettingsSubPage
import com.agclio.ui.designsystem.DsStatusTone
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.ui.unit.dp

/**
 * Dedicated top-level Root entry: one page, one primary button.
 * Granting Root in Magisk / KernelSU / APatch and tapping Enable verifies `su` + chroot,
 * switches the active independent Linux environment to Root Chroot, and best-effort lifts
 * Android's Phantom Process Killer limit in one step.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun RootAccessSettingsScreen(
    cardBg: Color,
    onOpenServers: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val linuxStates by LinuxEnvironmentManager.states.collectAsStateWithLifecycle()
    val executorRevision by LinuxEnvironmentManager.executorChanges.collectAsStateWithLifecycle()

    val installedDistros = remember(context, linuxStates) {
        LinuxTerminalRuntime.entries.filter { LinuxEnvironmentManager.installedImage(context, it) != null }
    }
    val currentDistro = remember(context, installedDistros) {
        RuntimeEnvironments.independentDistro(RuntimeEnvironments.current(context))
            ?.takeIf { it in installedDistros }
    }
    val targetDistro = currentDistro ?: installedDistros.firstOrNull()
    val targetIsRoot = remember(targetDistro, executorRevision) {
        targetDistro != null &&
            LinuxEnvironmentManager.executorPreference(context, targetDistro) == LinuxExecutorPreference.ROOT
    }

    var working by remember { mutableStateOf(false) }
    var workingLabel by remember { mutableStateOf<String?>(null) }
    var enablingA11y by remember { mutableStateOf(false) }
    var a11yRunning by remember { mutableStateOf(AndroidAutomation.isServiceRunning()) }
    var report by remember { mutableStateOf<RootDiagnosticReport?>(null) }
    var feedback by remember { mutableStateOf<Pair<String, DsStatusTone>?>(null) }

    // Never report Root as active from the preference file alone; verify actual su + chroot on entry.
    LaunchedEffect(targetDistro, targetIsRoot) {
        if (targetIsRoot && report == null) {
            val verified = withContext(Dispatchers.IO) {
                RootAccessManager.probeRoot(context)
            }
            report = verified
            if (!verified.isGrantedFull && feedback == null) {
                feedback = when (verified.state) {
                    RootAccessState.GRANTED_RESTRICTED -> context.getString(
                        R.string.linux_root_mode_restricted_hint,
                        verified.errorDetail ?: "restricted",
                    ) to DsStatusTone.WARNING
                    RootAccessState.NOT_GRANTED_OR_HIDDEN ->
                        context.getString(R.string.linux_root_mode_not_granted_hint) to DsStatusTone.WARNING
                    RootAccessState.UNAVAILABLE -> (verified.errorDetail
                        ?: context.getString(R.string.linux_executor_not_available)) to DsStatusTone.WARNING
                    RootAccessState.GRANTED_FULL -> null
                }
            }
        }
    }

    val rootVerified = report?.isGrantedFull == true
    val rootUnverified = targetIsRoot && report != null && !rootVerified
    val rootActive = targetIsRoot && rootVerified

    val statusHeadline = when {
        rootActive && targetDistro != null ->
            stringResource(R.string.linux_root_mode_status_enabled, targetDistro.title)
        rootUnverified && targetDistro != null ->
            stringResource(R.string.linux_root_mode_status_inactive, targetDistro.title)
        targetIsRoot && targetDistro != null ->
            stringResource(R.string.linux_root_mode_status_verifying, targetDistro.title)
        rootVerified ->
            stringResource(R.string.linux_root_mode_status_ready)
        else ->
            stringResource(R.string.linux_root_mode_status_idle)
    }

    fun disableRootMode() {
        val distro = targetDistro ?: return
        if (working || enablingA11y) return
        working = true
        workingLabel = context.getString(R.string.linux_executor_switching)
        feedback = null
        scope.launch {
            try {
                val fallback = if (LinuxEnvironmentManager.canExecute(context, LinuxExecPolicy.AGCLIO_RT)) {
                    LinuxExecutorPreference.AGCLIO_RT
                } else {
                    LinuxExecutorPreference.AUTO
                }
                LinuxEnvironmentManager.releaseAndSetExecutorPreference(
                    context = context,
                    distro = distro,
                    preference = fallback,
                    migrateHardlinks = true,
                )
                feedback = context.getString(R.string.linux_root_mode_disabled_hint) to DsStatusTone.NEUTRAL
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                feedback = (failure.message
                    ?: context.getString(R.string.linux_executor_cleanup_unconfirmed)) to DsStatusTone.WARNING
            } finally {
                working = false
                workingLabel = null
            }
        }
    }

    fun runOneTapEnable() {
        if (working || enablingA11y) return
        working = true
        workingLabel = context.getString(R.string.linux_root_mode_checking)
        feedback = null
        scope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    RootAccessManager.probeRoot(context)
                }
                report = result
                when (result.state) {
                    RootAccessState.GRANTED_FULL -> {
                        val ppkOk = withContext(Dispatchers.IO) {
                            RootAccessManager.disablePhantomProcessKiller().isSuccess
                        }
                        var switchError: String? = null
                        if (targetDistro != null && !targetIsRoot) {
                            workingLabel = context.getString(R.string.linux_executor_switching)
                            try {
                                LinuxEnvironmentManager.releaseAndSetExecutorPreference(
                                    context = context,
                                    distro = targetDistro,
                                    preference = LinuxExecutorPreference.ROOT,
                                    migrateHardlinks = true,
                                    verifiedRoot = result,
                                )
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (failure: Exception) {
                                switchError = failure.message
                                    ?: context.getString(R.string.linux_executor_cleanup_unconfirmed)
                            }
                        }
                        feedback = if (switchError != null) {
                            switchError to DsStatusTone.WARNING
                        } else {
                            val summary = listOfNotNull(
                                "uid=0",
                                result.managerHint,
                                result.selinuxMode,
                                if (result.globalMountNs == true) "global-ns" else null,
                                if (ppkOk) context.getString(R.string.linux_root_mode_ppk_lifted_short) else null,
                            ).joinToString(" · ")
                            summary to DsStatusTone.SUCCESS
                        }
                    }
                    RootAccessState.GRANTED_RESTRICTED -> {
                        feedback = context.getString(
                            R.string.linux_root_mode_restricted_hint,
                            result.errorDetail ?: "restricted",
                        ) to DsStatusTone.WARNING
                    }
                    RootAccessState.NOT_GRANTED_OR_HIDDEN -> {
                        feedback = context.getString(R.string.linux_root_mode_not_granted_hint) to DsStatusTone.WARNING
                    }
                    RootAccessState.UNAVAILABLE -> {
                        feedback = (result.errorDetail
                            ?: context.getString(R.string.linux_executor_not_available)) to DsStatusTone.WARNING
                    }
                }
            } finally {
                working = false
                workingLabel = null
            }
        }
    }

    DsSettingsSubPage {
        Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
            DsGroupedCard(containerColor = cardBg) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = AgclioDesign.spacing.lg, vertical = AgclioDesign.spacing.md),
                    verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
                ) {
                    Text(
                        text = statusHeadline,
                        style = AgclioDesign.typography.rowTitle,
                        color = when {
                            rootActive -> QuotaGreen
                            rootUnverified -> MaterialTheme.colorScheme.error
                            else -> MaterialTheme.colorScheme.onSurface
                        },
                    )
                    Text(
                        text = stringResource(R.string.linux_root_mode_simple_hint),
                        style = AgclioDesign.typography.rowSubtitle,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
                        verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
                    ) {
                        val showInstallLinux = report?.isGrantedFull == true && targetDistro == null
                        DsButton(
                            text = stringResource(
                                if (targetIsRoot) R.string.linux_root_mode_recheck_action
                                else R.string.linux_root_mode_one_tap_enable
                            ),
                            onClick = { runOneTapEnable() },
                            kind = if (targetIsRoot || showInstallLinux) DsButtonKind.SECONDARY else DsButtonKind.PRIMARY,
                            size = DsButtonSize.STANDARD,
                            loading = working,
                            enabled = !enablingA11y,
                        )
                        if (targetIsRoot && targetDistro != null) {
                            DsButton(
                                text = stringResource(R.string.linux_root_mode_disable_action),
                                onClick = { disableRootMode() },
                                kind = if (rootUnverified) DsButtonKind.PRIMARY else DsButtonKind.SECONDARY,
                                size = DsButtonSize.STANDARD,
                                enabled = !working && !enablingA11y,
                            )
                        }
                        if (showInstallLinux) {
                            DsButton(
                                text = stringResource(R.string.linux_root_mode_open_linux_install),
                                onClick = onOpenServers,
                                kind = DsButtonKind.PRIMARY,
                                size = DsButtonSize.STANDARD,
                                enabled = !working,
                            )
                        }
                        report?.let { currentReport ->
                            DsButton(
                                text = stringResource(R.string.linux_root_mode_copy_report),
                                onClick = {
                                    copyPlainTextToClipboard(context, "Agclio Root Diagnostics", currentReport.toCopyableReport())
                                    feedback = context.getString(R.string.linux_root_mode_copied_report) to DsStatusTone.NEUTRAL
                                },
                                kind = DsButtonKind.TEXT,
                                size = DsButtonSize.COMPACT,
                                enabled = !working,
                            )
                        }
                    }
                }
            }

            if (working) {
                DsLoadingRow(workingLabel ?: stringResource(R.string.linux_root_mode_checking))
            }

            feedback?.let { (message, tone) ->
                DsHintBanner(text = message, tone = tone)
            }

            if (report?.isGrantedFull == true && targetDistro == null) {
                DsHintBanner(
                    text = stringResource(R.string.linux_root_mode_install_distro_first),
                    tone = DsStatusTone.WARNING,
                )
            }
        }

        Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
            DsSectionHeader(stringResource(R.string.linux_root_mode_capabilities_title))
            DsSettingsGroup(3, containerColor = cardBg, dividerStartIndent = 54.dp) { index ->
                when (index) {
                    0 -> {
                        val linuxValue = when {
                            rootActive && targetDistro != null ->
                                "${stringResource(R.string.agclio_agent_enabled)} · ${targetDistro.title}"
                            rootUnverified && targetDistro != null ->
                                "${stringResource(R.string.linux_root_mode_cap_inactive)} · ${targetDistro.title}"
                            targetDistro != null -> targetDistro.title
                            else -> stringResource(R.string.android_dev_screen_not_installed)
                        }
                        DsSettingsRow(
                            title = stringResource(R.string.linux_root_mode_cap_linux_title),
                            subtitle = stringResource(R.string.linux_root_mode_cap_linux_subtitle),
                            icon = DsRoundedIcons.Terminal,
                            trailing = {
                                Text(
                                    text = linuxValue,
                                    color = when {
                                        rootActive -> QuotaGreen
                                        rootUnverified -> MaterialTheme.colorScheme.error
                                        else -> MaterialTheme.colorScheme.onSurfaceVariant
                                    },
                                    style = AgclioDesign.typography.rowSubtitle,
                                )
                            },
                            showChevron = targetDistro == null,
                            onClick = if (targetDistro == null) onOpenServers else null,
                        )
                    }
                    1 -> {
                        val hostActive = rootVerified
                        DsSettingsRow(
                            title = stringResource(R.string.linux_root_mode_cap_host_title),
                            subtitle = stringResource(R.string.linux_root_mode_cap_host_subtitle),
                            icon = DsRoundedIcons.Device,
                            trailing = {
                                Text(
                                    text = stringResource(
                                        when {
                                            hostActive -> R.string.agclio_agent_enabled
                                            rootUnverified -> R.string.linux_root_mode_cap_inactive
                                            else -> R.string.linux_root_mode_cap_auto_with_root
                                        }
                                    ),
                                    color = when {
                                        hostActive -> QuotaGreen
                                        rootUnverified -> MaterialTheme.colorScheme.error
                                        else -> MaterialTheme.colorScheme.onSurfaceVariant
                                    },
                                    style = AgclioDesign.typography.rowSubtitle,
                                )
                            },
                        )
                    }
                    else -> {
                        val canEnableA11y = !a11yRunning && rootVerified
                        DsSettingsRow(
                            title = stringResource(R.string.android_automation_screen_accessibility_service),
                            subtitle = stringResource(R.string.linux_root_mode_cap_a11y_subtitle),
                            icon = DsRoundedIcons.Touch,
                            trailing = {
                                if (canEnableA11y) {
                                    DsButton(
                                        text = stringResource(R.string.linux_root_mode_enable_a11y_action),
                                        onClick = {
                                            if (enablingA11y || working) return@DsButton
                                            enablingA11y = true
                                            feedback = null
                                            scope.launch {
                                                try {
                                                    val res = AndroidAutomation.enableViaRoot(context)
                                                    a11yRunning = AndroidAutomation.isServiceRunning()
                                                    feedback = if (res.isSuccess && a11yRunning) {
                                                        context.getString(R.string.agclio_ui_accessibility_enabled) to DsStatusTone.SUCCESS
                                                    } else {
                                                        (res.exceptionOrNull()?.message
                                                            ?: context.getString(R.string.agclio_ui_accessibility_not_running)) to DsStatusTone.WARNING
                                                    }
                                                } finally {
                                                    enablingA11y = false
                                                }
                                            }
                                        },
                                        kind = DsButtonKind.SECONDARY,
                                        size = DsButtonSize.COMPACT,
                                        loading = enablingA11y,
                                        enabled = !working,
                                    )
                                } else {
                                    Text(
                                        text = stringResource(
                                            if (a11yRunning) R.string.agclio_ui_accessibility_enabled
                                            else R.string.settings_off
                                        ),
                                        color = if (a11yRunning) QuotaGreen else MaterialTheme.colorScheme.onSurfaceVariant,
                                        style = AgclioDesign.typography.rowSubtitle,
                                    )
                                }
                            },
                        )
                    }
                }
            }
        }
    }
}
