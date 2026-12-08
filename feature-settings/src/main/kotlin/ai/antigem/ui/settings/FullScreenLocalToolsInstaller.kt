package ai.antigem.ui.settings

import ai.antigem.ui.designsystem.DsLogPanel
import ai.antigem.ui.designsystem.dsGroupedCanvasColor
import ai.antigem.ui.components.LinuxDistroBrandLogo
import ai.antigem.ui.designsystem.DsRoundedIcons

import ai.antigem.core.resources.R
import ai.antigem.data.agent.acp.AcpPreferences
import ai.antigem.domain.model.AgentKind
import ai.antigem.data.local.BootstrapSource
import ai.antigem.data.local.InstallMode
import ai.antigem.data.local.LinuxEnvironmentManager
import ai.antigem.data.local.LinuxInstallPhase
import ai.antigem.data.local.LinuxTerminalRuntime
import ai.antigem.data.local.RuntimeEnvironmentHealth
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.data.local.LocalEnvironmentManager
import ai.antigem.data.local.LocalInstallerState
import ai.antigem.data.local.RootfsMirror
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.theme.AntiGemDesign
import ai.antigem.theme.AppColors
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsRadioButton
import ai.antigem.ui.designsystem.DsSectionHeader
import ai.antigem.ui.designsystem.dsStatusContentColor
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.ui.semantics.Role
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsCheckbox
import ai.antigem.ui.designsystem.DsDisclosureHeader
import ai.antigem.ui.designsystem.DsExpandableContent
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.ui.designsystem.DsPageFrame
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.dsGroupedCardColor
import ai.antigem.ui.designsystem.dsSoftSelectedFill
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val INDEPENDENT_UBUNTU_SOURCE = 3

/** First-launch setup of the local Linux environment (bootstrap / rootfs): pick a source, then watch it install. */
@Composable
fun FullScreenLocalToolsInstaller(
    authPreferences: AuthPreferences,
    onSkip: () -> Unit,
    onComplete: () -> Unit
) {
    val context = LocalContext.current
    val installerState by LocalEnvironmentManager.installerState.collectAsState()
    val installerLogs by LocalEnvironmentManager.installerLogs.collectAsState()
    val scope = rememberCoroutineScope()
    val ubuntu = LinuxTerminalRuntime.UBUNTU
    val linuxStates by LinuxEnvironmentManager.states.collectAsState()
    val ubuntuStatus = linuxStates[ubuntu]
    val ubuntuInstalled = remember(context, ubuntuStatus) { LinuxEnvironmentManager.installed(context, ubuntu) }
    val ubuntuAvailable = remember(context) { LinuxEnvironmentManager.supported(context) }
    val ubuntuInstalling = ubuntuStatus?.phase?.busy == true
    val ubuntuCancellable = ubuntuStatus?.phase?.cancellable == true
    var checkingUbuntu by remember { mutableStateOf(false) }
    var ubuntuError by remember { mutableStateOf<String?>(null) }
    val missingUbuntu = stringResource(R.string.linux_independent_install)

    val isInstalling = installerState is LocalInstallerState.Downloading ||
        installerState is LocalInstallerState.Extracting ||
        installerState is LocalInstallerState.Configuring ||
        installerState is LocalInstallerState.Verifying || ubuntuInstalling || checkingUbuntu

    val activity = (context as? android.app.Activity) ?: ((context as? android.content.ContextWrapper)?.baseContext as? android.app.Activity)
    DisposableEffect(isInstalling) {
        val window = activity?.window
        if (isInstalling) {
            window?.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window?.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        onDispose {
            window?.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    val hasExistingEnv = remember(context) { LocalEnvironmentManager.isTermuxInstalled(context) }
    var selectedSourceType by androidx.compose.runtime.saveable.rememberSaveable {
        mutableStateOf(if (ubuntuAvailable && !hasExistingEnv) INDEPENDENT_UBUNTU_SOURCE else 0)
    }
    var selectedFileUri by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf<Uri?>(null) }
    var overwriteHomeFromZip by remember { mutableStateOf(false) }
    var showChrootSetup by remember { mutableStateOf(false) }
    if (showChrootSetup) {
        ai.antigem.ui.settings.chroot.ChrootSetupDialog(
            onDismiss = { showChrootSetup = false },
            onDone = {
                showChrootSetup = false
                onComplete()
            }
        )
    }
    var showLogs by remember { mutableStateOf(false) }
    var showGuide by remember { mutableStateOf(false) }
    var showHardware by remember { mutableStateOf(false) }
    var selectedMirror by remember { mutableStateOf(RootfsMirror.GITHUB) }
    var lastMirror by remember { mutableStateOf<RootfsMirror?>(null) }

    val zipPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.GetContent()
    ) { uri: Uri? ->
        if (uri != null) {
            selectedFileUri = uri
            selectedSourceType = 2
        }
    }

    fun installFull() {
        lastMirror = selectedMirror
        LocalEnvironmentManager.launchInstall(context, authPreferences, BootstrapSource.Auto(selectedMirror))
    }

    fun installSelected(fallbackToAuto: Boolean) {
        // Finish or cancel the running install before starting another source.
        if (ubuntuInstalling) {
            if (ubuntuCancellable) LinuxEnvironmentManager.cancel(ubuntu)
            return
        }
        when (selectedSourceType) {
            0 -> installFull()
            1 -> {
                lastMirror = null
                LocalEnvironmentManager.launchInstall(context, authPreferences, BootstrapSource.BaseMinimum)
            }
            INDEPENDENT_UBUNTU_SOURCE -> {
                ubuntuError = null
                when {
                    !ubuntuInstalled -> LinuxEnvironmentManager.start(context, ubuntu)
                    !checkingUbuntu -> {
                        checkingUbuntu = true
                        scope.launch {
                            try {
                                withContext(Dispatchers.IO) {
                                    when (val health = RuntimeEnvironments.independentLinux(context, ubuntu).health()) {
                                        RuntimeEnvironmentHealth.Available -> Unit
                                        RuntimeEnvironmentHealth.Missing -> error(missingUbuntu)
                                        is RuntimeEnvironmentHealth.Unavailable -> error(health.reason)
                                    }
                                    authPreferences.setEnvironmentType(RuntimeEnvironments.independentSelection(ubuntu))
                                    authPreferences.applyLocalRuntimeUrls(chroot = false)
                                    AcpPreferences.get(context).selectIfUnset(AgentKind.AGY, "acp")
                                }
                                onComplete()
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (failure: Exception) {
                                ubuntuError = failure.message ?: failure.javaClass.simpleName
                            } finally {
                                checkingUbuntu = false
                            }
                        }
                    }
                }
            }
            2 -> {
                val uri = selectedFileUri
                when {
                    uri != null -> {
                        lastMirror = null
                        val mode = if (hasExistingEnv && overwriteHomeFromZip) InstallMode.RESTORE_FULL_BACKUP else null
                        LocalEnvironmentManager.launchInstall(context, authPreferences, BootstrapSource.LocalZipUri(uri), mode)
                    }
                    fallbackToAuto -> installFull()
                    else -> zipPickerLauncher.launch("*/*")
                }
            }
        }
    }

    val canSkipTop = installerState !is LocalInstallerState.Downloading && installerState !is LocalInstallerState.Extracting &&
        installerState !is LocalInstallerState.Success && !ubuntuInstalling && !checkingUbuntu

    DsPageFrame(
        insets = WindowInsets.safeDrawing,
        header = {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp)
                    .padding(horizontal = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.End
            ) {
                if (canSkipTop) {
                    DsButton(
                        text = stringResource(R.string.agent_question_panel_skip),
                        kind = DsButtonKind.TEXT,
                        contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                        minHeight = AntiGemDesign.sizes.touchTarget,
                        onClick = onSkip
                    )
                }
            }
        },
        footer = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 24.dp, end = 24.dp, top = 8.dp, bottom = 20.dp),
                verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.md)
            ) {
                when (val state = installerState) {
                    is LocalInstallerState.Idle -> {
                        PrimaryButton(
                            text = when (if (ubuntuInstalling) INDEPENDENT_UBUNTU_SOURCE else selectedSourceType) {
                                0 -> stringResource(R.string.settings_install_full, LocalEnvironmentManager.ROOTFS_SIZE_LABEL)
                                1 -> stringResource(R.string.settings_install_minimal)
                                INDEPENDENT_UBUNTU_SOURCE -> stringResource(when {
                                    checkingUbuntu -> R.string.bridge_ui_checking
                                    ubuntuCancellable -> R.string.accounts_ui_cancel
                                    ubuntuInstalling -> R.string.linux_maintenance_working
                                    ubuntuInstalled -> R.string.settings_start_using
                                    ubuntuStatus?.phase in setOf(LinuxInstallPhase.FAILED, LinuxInstallPhase.CANCELLED) ->
                                        R.string.checkpoint_restore_sheet_try_again
                                    else -> R.string.linux_independent_install
                                })
                                else -> if (selectedFileUri != null) stringResource(R.string.settings_install_zip) else stringResource(R.string.settings_choose_zip)
                            },
                            icon = if (ubuntuCancellable) DsRoundedIcons.Stop else DsRoundedIcons.Download,
                            enabled = !checkingUbuntu && (!ubuntuInstalling || ubuntuCancellable),
                            onClick = { installSelected(fallbackToAuto = false) }
                        )
                        if (!checkingUbuntu) SecondaryButton(
                            stringResource(if (ubuntuInstalling) R.string.settings_continue_background else R.string.settings_skip_for_now),
                            onClick = onSkip
                        )
                    }

                    is LocalInstallerState.AwaitingConfirmation -> {
                        PrimaryButton(
                            text = stringResource(R.string.settings_confirm_install),
                            icon = DsRoundedIcons.Download,
                            onClick = {
                                LocalEnvironmentManager.launchInstall(context, authPreferences, BootstrapSource.DirectUrl(state.packageInfo.url))
                            }
                        )
                        SecondaryButton(stringResource(R.string.settings_change_source)) { LocalEnvironmentManager.resetState() }
                    }

                    is LocalInstallerState.Discovering -> SecondaryButton(stringResource(R.string.accounts_ui_cancel)) { LocalEnvironmentManager.resetState() }

                    is LocalInstallerState.Downloading,
                    is LocalInstallerState.Extracting,
                    is LocalInstallerState.Configuring,
                    is LocalInstallerState.Verifying -> SecondaryButton(stringResource(R.string.settings_continue_background), onClick = onSkip)

                    is LocalInstallerState.Success -> PrimaryButton(stringResource(R.string.settings_start_using), DsRoundedIcons.Check, onClick = onComplete)

                    is LocalInstallerState.Error -> {
                        val failedMirror = lastMirror
                        if (failedMirror != null) {
                            MirrorChooser(selected = selectedMirror, onSelect = { selectedMirror = it })
                            if (selectedMirror == failedMirror) {
                                PrimaryButton(stringResource(R.string.settings_retry_mirror, selectedMirror.label), DsRoundedIcons.Refresh) { installFull() }
                            } else {
                                PrimaryButton(stringResource(R.string.settings_download_mirror, selectedMirror.label), DsRoundedIcons.Download) { installFull() }
                            }
                        } else {
                            PrimaryButton(stringResource(R.string.checkpoint_restore_sheet_try_again), DsRoundedIcons.Refresh) { installSelected(fallbackToAuto = true) }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.md)) {
                            SecondaryButton(stringResource(R.string.settings_change_source), Modifier.weight(1f)) { LocalEnvironmentManager.resetState() }
                            SecondaryButton(stringResource(R.string.agent_question_panel_skip), Modifier.weight(1f), onSkip)
                        }
                    }
                }
            }
        }
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            InstallerHero(installerState, mirrorChoice = lastMirror != null)
            Spacer(modifier = Modifier.height(AntiGemDesign.spacing.lg))

            when (val state = installerState) {
                    is LocalInstallerState.Idle -> SourcePicker(
                        selected = if (ubuntuInstalling) INDEPENDENT_UBUNTU_SOURCE else selectedSourceType,
                        selectedFileName = selectedFileUri?.toString()?.substringAfterLast("/"),
                        selectedMirror = selectedMirror,
                        hasExistingEnv = hasExistingEnv,
                        overwriteHomeFromZip = overwriteHomeFromZip,
                        onOverwriteHomeChange = { overwriteHomeFromZip = it },
                        onSelectMirror = { selectedMirror = it },
                        onSelect = { if (!checkingUbuntu && !ubuntuInstalling) selectedSourceType = it },
                        onPickZip = { if (!checkingUbuntu && !ubuntuInstalling) zipPickerLauncher.launch("*/*") },
                        onOpenChroot = { if (!checkingUbuntu && !ubuntuInstalling) showChrootSetup = true },
                        showIndependentUbuntu = ubuntuAvailable,
                        independentUbuntuStatus = when (ubuntuStatus?.phase) {
                            LinuxInstallPhase.DOWNLOADING ->
                                listOfNotNull(stringResource(R.string.linux_independent_downloading, ubuntuStatus.percent),
                                    ubuntuStatus.detail).joinToString(" · ")
                            LinuxInstallPhase.EXTRACTING -> stringResource(R.string.linux_independent_extracting)
                            LinuxInstallPhase.VERIFYING -> stringResource(R.string.linux_maintenance_verifying)
                            LinuxInstallPhase.MAINTAINING -> stringResource(R.string.linux_maintenance_working)
                            LinuxInstallPhase.READY -> ubuntuError ?: stringResource(R.string.settings_start_using)
                            LinuxInstallPhase.FAILED -> stringResource(R.string.linux_independent_failed, ubuntuStatus.error.orEmpty())
                            LinuxInstallPhase.CANCELLED -> stringResource(R.string.linux_independent_cancelled)
                            else -> ubuntuError
                        }
                    )

                    is LocalInstallerState.Discovering -> InstallerCard {
                        DsLoadingRow(state.message)
                    }

                    is LocalInstallerState.AwaitingConfirmation -> {
                        val info = state.packageInfo
                        InstallerCard {
                            InstallerDetailRow(stringResource(R.string.full_screen_local_tools_installer_release), info.releaseTag)
                            InstallerDetailRow(stringResource(R.string.full_screen_local_tools_installer_architecture), info.arch)
                            InstallerDetailRow(stringResource(R.string.full_screen_local_tools_installer_download_size), info.sizeFormatted)
                            DsHairlineDivider(Modifier.padding(vertical = 10.dp))
                            Text(
                                text = info.url,
                                style = AntiGemDesign.typography.codeInline,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }

                    is LocalInstallerState.Downloading,
                    is LocalInstallerState.Extracting,
                    is LocalInstallerState.Configuring,
                    is LocalInstallerState.Verifying -> InstallSteps(state)

                    is LocalInstallerState.Success -> DsHintBanner(
                        text = stringResource(R.string.full_screen_local_tools_installer_the_terminal_the_ide_backend_and_the),
                        icon = DsRoundedIcons.Success,
                        tone = DsStatusTone.SUCCESS
                    )

                    is LocalInstallerState.Error -> DsHintBanner(
                        text = state.errorMessage,
                        icon = DsRoundedIcons.Error,
                        tone = DsStatusTone.DANGER
                    )
            }

            if (installerState is LocalInstallerState.Idle) {
                Spacer(modifier = Modifier.height(AntiGemDesign.spacing.lg))
                FeatureGuideRow(title = stringResource(R.string.linux_install_guide_title),
                    subtitle = stringResource(R.string.linux_install_guide_subtitle),
                    onClick = { showGuide = true })
                DsDisclosureHeader(title = stringResource(R.string.local_tools_install_dialog_device_hardware_capabilities),
                    expanded = showHardware, onToggle = { showHardware = !showHardware }, compact = true)
                DsExpandableContent(expanded = showHardware) { InstallerHardwareInfo() }
            }

            if (installerState !is LocalInstallerState.Idle && installerLogs.isNotEmpty()) {
                Spacer(modifier = Modifier.height(AntiGemDesign.spacing.md))
                InstallerLog(installerLogs, expanded = showLogs, onToggle = { showLogs = !showLogs })
            }
            Spacer(modifier = Modifier.height(AntiGemDesign.spacing.lg))
        }
    }
    if (showGuide) FeatureGuideDialog(title = stringResource(R.string.linux_install_guide_title),
        onDismiss = { showGuide = false }) {
        FeatureGuideSection(stringResource(R.string.linux_guide_mode_title),
            stringResource(R.string.linux_guide_termux),
            stringResource(R.string.linux_guide_independent),
            stringResource(R.string.linux_guide_chroot))
        FeatureGuideSection(stringResource(R.string.linux_install_guide_sources),
            stringResource(R.string.linux_install_guide_full),
            stringResource(R.string.linux_install_guide_minimal),
            stringResource(R.string.linux_install_guide_zip))
        FeatureGuideSection(stringResource(R.string.linux_guide_get_started),
            stringResource(R.string.linux_guide_components),
            stringResource(R.string.linux_install_guide_logs))
    }
}

@Composable
private fun InstallerHero(state: LocalInstallerState, mirrorChoice: Boolean = false) {
    val (icon, tint) = when (state) {
        is LocalInstallerState.Success -> DsRoundedIcons.Check to dsStatusContentColor(DsStatusTone.SUCCESS)
        is LocalInstallerState.Error -> DsRoundedIcons.Error to dsStatusContentColor(DsStatusTone.DANGER)
        else -> DsRoundedIcons.Runtime to DsRoundedIcons.foreground()
    }
    Icon(imageVector = icon, contentDescription = null, tint = tint, modifier = Modifier.size(48.dp))
    Spacer(modifier = Modifier.height(AntiGemDesign.spacing.lg))
    Text(
        text = when (state) {
            is LocalInstallerState.Success -> stringResource(R.string.full_screen_local_tools_installer_you_re_all_set)
            is LocalInstallerState.Error -> stringResource(R.string.full_screen_local_tools_installer_setup_didn_t_finish)
            is LocalInstallerState.Idle -> stringResource(R.string.full_screen_local_tools_installer_set_up_your_linux_environment)
            is LocalInstallerState.Discovering -> stringResource(R.string.full_screen_local_tools_installer_finding_the_latest_release)
            is LocalInstallerState.AwaitingConfirmation -> stringResource(R.string.full_screen_local_tools_installer_ready_to_install)
            is LocalInstallerState.Downloading,
            is LocalInstallerState.Extracting,
            is LocalInstallerState.Configuring,
            is LocalInstallerState.Verifying -> stringResource(R.string.full_screen_local_tools_installer_installing)
        },
        style = AntiGemDesign.typography.pageTitle,
        color = MaterialTheme.colorScheme.onSurface,
        textAlign = TextAlign.Center
    )
    Spacer(modifier = Modifier.height(8.dp))
    Text(
        text = when (state) {
            is LocalInstallerState.Success -> stringResource(R.string.full_screen_local_tools_installer_the_shell_core_tools_and_agy_tools)
            is LocalInstallerState.Error -> if (mirrorChoice && LocalEnvironmentManager.ROOTFS_MIRRORS.size > 1) {
                stringResource(R.string.settings_full_environment_error_multiple_mirrors)
            } else if (mirrorChoice) {
                stringResource(R.string.settings_full_environment_error_single_mirror)
            } else {
                stringResource(R.string.settings_full_environment_error_zip)
            }
            is LocalInstallerState.Idle -> stringResource(R.string.full_screen_local_tools_installer_antigem_runs_its_terminal_ide_and_agents)
            is LocalInstallerState.Discovering -> stringResource(R.string.full_screen_local_tools_installer_checking_for_the_latest_verified_archive)
            is LocalInstallerState.AwaitingConfirmation -> stringResource(R.string.full_screen_local_tools_installer_review_the_details_and_confirm)
            else -> stringResource(R.string.full_screen_local_tools_installer_this_takes_a_few_minutes_you_can)
        },
        style = AntiGemDesign.typography.rowSubtitle,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        textAlign = TextAlign.Center,
        modifier = Modifier.padding(horizontal = 8.dp)
    )
}

@Composable
private fun SourcePicker(
    selected: Int,
    selectedFileName: String?,
    selectedMirror: RootfsMirror,
    hasExistingEnv: Boolean,
    overwriteHomeFromZip: Boolean,
    onOverwriteHomeChange: (Boolean) -> Unit,
    onSelectMirror: (RootfsMirror) -> Unit,
    onSelect: (Int) -> Unit,
    onPickZip: () -> Unit,
    onOpenChroot: () -> Unit,
    showIndependentUbuntu: Boolean,
    independentUbuntuStatus: String?
) {
    Column(Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.md)) {
        SourceOption(
            icon = DsRoundedIcons.Download,
            title = stringResource(R.string.settings_full_environment),
            tag = stringResource(R.string.settings_full_environment_size, LocalEnvironmentManager.ROOTFS_SIZE_LABEL),
            description = stringResource(R.string.settings_full_environment_desc),
            selected = selected == 0,
            onClick = { onSelect(0) }
        ) {
            DsExpandableContent(expanded = selected == 0) {
                Column(modifier = Modifier.padding(top = AntiGemDesign.spacing.md, bottom = AntiGemDesign.spacing.md)) {
                    MirrorChooser(selected = selectedMirror, onSelect = onSelectMirror)
                }
            }
        }
        SourceOption(
            icon = DsRoundedIcons.Bolt,
            title = stringResource(R.string.settings_minimal_environment),
            tag = "~33 MB",
            description = stringResource(R.string.settings_minimal_environment_desc, LocalEnvironmentManager.getBootstrapArch()),
            selected = selected == 1,
            onClick = { onSelect(1) }
        )
        if (showIndependentUbuntu) SourceOption(
            icon = DsRoundedIcons.Runtime,
            title = LinuxTerminalRuntime.UBUNTU.title,
            leading = { LinuxDistroBrandLogo(LinuxTerminalRuntime.UBUNTU.name) },
            tag = stringResource(R.string.linux_independent_no_root),
            description = independentUbuntuStatus ?: stringResource(R.string.linux_independent_setup_description),
            selected = selected == INDEPENDENT_UBUNTU_SOURCE,
            onClick = { onSelect(INDEPENDENT_UBUNTU_SOURCE) }
        )
        SourceOption(
            icon = DsRoundedIcons.Runtime,
            title = "Ubuntu chroot（root）",
            leading = { LinuxDistroBrandLogo(LinuxTerminalRuntime.UBUNTU.name) },
            tag = stringResource(R.string.linux_install_root_required),
            description = stringResource(R.string.linux_install_chroot_description),
            selected = false,
            selectable = false,
            onClick = onOpenChroot
        )
        SourceOption(
            icon = DsRoundedIcons.FolderOpen,
            title = stringResource(R.string.settings_zip_environment),
            tag = null,
            description = stringResource(R.string.settings_zip_environment_desc),
            selected = selected == 2,
            onClick = { onSelect(2) }
        ) {
            DsExpandableContent(expanded = selected == 2) {
                Column(modifier = Modifier.padding(top = AntiGemDesign.spacing.md, bottom = AntiGemDesign.spacing.md)) {
                    DsButton(
                        text = if (selectedFileName != null) stringResource(R.string.full_screen_local_tools_installer_choose_another_file) else stringResource(R.string.full_screen_local_tools_installer_choose_file),
                        kind = DsButtonKind.SECONDARY,
                        modifier = Modifier.fillMaxWidth(),
                        onClick = onPickZip
                    )
                    if (selectedFileName != null) {
                        Text(
                            text = selectedFileName,
                            style = AntiGemDesign.typography.codeInline,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(top = 8.dp)
                        )
                    }
                    if (hasExistingEnv) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 8.dp)
                                .clickable { onOverwriteHomeChange(!overwriteHomeFromZip) }
                        ) {
                            DsCheckbox(
                                checked = overwriteHomeFromZip,
                                onCheckedChange = onOverwriteHomeChange
                            )
                            Text(
                                text = "完整恢复备份（覆盖 home/；默认仅修复系统并保留项目与登录状态）",
                                style = AntiGemDesign.typography.rowSubtitle,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun MirrorChooser(selected: RootfsMirror, onSelect: (RootfsMirror) -> Unit) {
    val uriHandler = LocalUriHandler.current
    val mirrors = LocalEnvironmentManager.ROOTFS_MIRRORS
    DsSettingsGroup(mirrors.size, modifier = Modifier.selectableGroup()) { index ->
        val mirror = mirrors[index]
        DsSettingsRow(
            title = mirror.label,
            modifier = Modifier.selectable(selected = mirror == selected, role = Role.RadioButton, onClick = { onSelect(mirror) }),
            trailing = {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (mirror == selected) Icon(DsRoundedIcons.Check, null, tint = MaterialTheme.colorScheme.onSurface)
                    else Spacer(Modifier.size(24.dp))
                    DsIconButton(icon = DsRoundedIcons.External,
                        label = stringResource(R.string.full_screen_local_tools_installer_open_the_download_page, mirror.label.toString()),
                        onClick = { runCatching { uriHandler.openUri(LocalEnvironmentManager.rootfsPage(mirror)) } })
                }
            }
        )
    }
}

@Composable
internal fun SourceOption(
    icon: ImageVector,
    title: String,
    tag: String?,
    description: String,
    selected: Boolean,
    selectable: Boolean = true,
    onClick: () -> Unit,
    leading: (@Composable () -> Unit)? = null,
    extra: @Composable ColumnScope.() -> Unit = {}
) {
    DsGroupedCard(containerColor = if (selected) dsSoftSelectedFill() else dsGroupedCardColor()) {
        Column(
            modifier = if (selectable) Modifier.selectable(selected = selected, role = Role.RadioButton, onClick = onClick)
                else Modifier.clickable(onClick = onClick)
        ) {
            DsSettingsRow(
                title = title,
                icon = icon,
                leading = leading,
                subtitle = tag,
                trailing = if (selectable) { { if (selected) Icon(DsRoundedIcons.Check, null, tint = MaterialTheme.colorScheme.onSurface) else Spacer(Modifier.size(24.dp)) } } else null,
                showChevron = !selectable
            )
            Column(Modifier.fillMaxWidth().padding(start = AntiGemDesign.spacing.lg, end = AntiGemDesign.spacing.lg, bottom = AntiGemDesign.spacing.md),
                verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.xs)) {
                Hint(description)
            }
        }
        Column(Modifier.fillMaxWidth().padding(horizontal = AntiGemDesign.spacing.md)) { extra() }
    }
}

@Composable
internal fun InstallSteps(state: LocalInstallerState) {
    val active = when (state) {
        is LocalInstallerState.Downloading -> 0
        is LocalInstallerState.Extracting -> 1
        is LocalInstallerState.Configuring -> 2
        is LocalInstallerState.Verifying -> 3
        else -> return
    }
    val titles = listOf(
        stringResource(R.string.local_tools_install_dialog_step_1_downloading_importing),
        stringResource(R.string.local_tools_install_dialog_step_2_unzipping_extracting),
        stringResource(R.string.local_tools_install_dialog_step_3_configuring_shell_permissions),
        stringResource(R.string.local_tools_install_dialog_step_4_verifying_local_environment)
    )
    InstallerCard {
        titles.forEachIndexed { index, title ->
            if (index > 0) DsHairlineDivider()
            if (index == active) {
                DsLoadingRow(title)
                // Runtime totals may be estimates; do not display an unverified percentage.
                when (state) {
                    is LocalInstallerState.Downloading -> {
                        if (state.bytesDownloaded > 0) StepDetail(LocalEnvironmentManager.formatFileSize(state.bytesDownloaded), mono = true)
                        StepDetail(state.speedText)
                    }
                    is LocalInstallerState.Extracting -> StepDetail(state.currentFileName, mono = true)
                    is LocalInstallerState.Configuring -> StepDetail(state.stepDescription)
                    is LocalInstallerState.Verifying -> StepDetail(state.testName, mono = true)
                    else -> Unit
                }
            } else {
                DsSettingsRow(title = title, leading = {
                    if (index < active) Icon(DsRoundedIcons.Check, null,
                        tint = dsStatusContentColor(DsStatusTone.SUCCESS), modifier = Modifier.size(DsRoundedIcons.settingsSize))
                    else Text("${index + 1}", style = AntiGemDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.onSurfaceVariant)
                })
            }
        }
    }
}

@Composable
private fun StepDetail(text: String, mono: Boolean = false) {
    Text(text = text, style = if (mono) AntiGemDesign.typography.codeInline else AntiGemDesign.typography.rowSubtitle,
        color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(vertical = AntiGemDesign.spacing.xs))
}

@Composable
private fun InstallerCard(content: @Composable ColumnScope.() -> Unit) {
    DsGroupedCard {
        Column(modifier = Modifier.padding(AntiGemDesign.spacing.md), content = content)
    }
}

@Composable
internal fun InstallerDetailRow(label: String, value: String, valueColor: Color = MaterialTheme.colorScheme.onSurface) {
    Row(modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        Text(label, style = AntiGemDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f).padding(end = AntiGemDesign.spacing.sm))
        Text(value, style = AntiGemDesign.typography.codeInline, color = valueColor, modifier = Modifier.weight(1f), textAlign = TextAlign.End)
    }
}

@Composable
internal fun InstallerHardwareInfo() {
    val hw = remember { LocalEnvironmentManager.getDeviceHardwareInfo() }
    DsGroupedCard {
        Column(Modifier.padding(AntiGemDesign.spacing.md)) {
            DsSectionHeader(stringResource(R.string.local_tools_install_dialog_device_hardware_capabilities))
            InstallerDetailRow(stringResource(R.string.local_tools_install_dialog_arch), hw.arch)
            DsHairlineDivider()
            InstallerDetailRow(stringResource(R.string.local_tools_install_dialog_address_space),
                when (hw.vaBits) {
                    48 -> stringResource(R.string.local_tools_install_dialog_48_bit)
                    39 -> stringResource(R.string.local_tools_install_dialog_39_bit)
                    else -> "N/A"
                }, dsStatusContentColor(when (hw.vaBits) {
                    48 -> DsStatusTone.SUCCESS
                    39 -> DsStatusTone.WARNING
                    else -> DsStatusTone.NEUTRAL
                }))
            DsHairlineDivider()
            InstallerDetailRow(stringResource(R.string.local_tools_install_dialog_atomics),
                when (hw.hasAtomics) {
                    true -> stringResource(R.string.local_tools_install_dialog_supported)
                    false -> stringResource(R.string.claude_providers_page_none)
                    else -> "N/A"
                }, dsStatusContentColor(when (hw.hasAtomics) {
                    true -> DsStatusTone.SUCCESS
                    false -> DsStatusTone.DANGER
                    else -> DsStatusTone.NEUTRAL
                }))
        }
    }
}

@Composable
internal fun InstallerLog(lines: List<String>, expanded: Boolean, onToggle: () -> Unit) {
    Column(modifier = Modifier.fillMaxWidth()) {
        DsDisclosureHeader(
            title = stringResource(R.string.local_tools_install_dialog_installation_logs, lines.size.toString()),
            expanded = expanded, onToggle = onToggle, compact = true
        )
        DsExpandableContent(expanded = expanded) {
            if (lines.isEmpty()) {
                Hint(stringResource(R.string.local_tools_install_dialog_logs_will_appear_here_once_installation_begins))
            } else {
                DsLogPanel(lines = lines, maxHeight = 180.dp)
            }
        }
    }
}

@Composable
private fun PrimaryButton(text: String, icon: ImageVector?, enabled: Boolean = true, onClick: () -> Unit) {
    DsButton(
        text = text,
        onClick = onClick,
        kind = DsButtonKind.PRIMARY,
        enabled = enabled,
        leadingIcon = icon,
        modifier = Modifier.fillMaxWidth(),
        minHeight = AntiGemDesign.sizes.touchTarget
    )
}

@Composable
private fun SecondaryButton(text: String, modifier: Modifier = Modifier.fillMaxWidth(), onClick: () -> Unit) {
    DsButton(
        text = text,
        onClick = onClick,
        kind = DsButtonKind.SECONDARY,
        modifier = modifier,
        minHeight = AntiGemDesign.sizes.touchTarget
    )
}
