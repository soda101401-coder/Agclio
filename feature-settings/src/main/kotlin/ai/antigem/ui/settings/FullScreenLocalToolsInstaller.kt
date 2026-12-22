package ai.antigem.ui.settings

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import ai.antigem.core.resources.R
import ai.antigem.data.agent.acp.AcpPreferences
import ai.antigem.data.local.LinuxEnvironmentManager
import ai.antigem.data.local.LinuxImageSourcePreference
import ai.antigem.data.local.LinuxInstallPhase
import ai.antigem.data.local.LinuxTerminalRuntime
import ai.antigem.data.local.LocalEnvironmentManager
import ai.antigem.ui.settings.root.RootUbuntuActivity
import ai.antigem.data.local.RuntimeEnvironmentHealth
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.domain.model.AgentKind
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.components.LinuxDistroBrandLogo
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsDisclosureHeader
import ai.antigem.ui.designsystem.DsExpandableContent
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsPageFrame
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSectionHeader
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.dsGroupedCardColor
import ai.antigem.ui.designsystem.dsSoftSelectedFill
import ai.antigem.ui.designsystem.dsStatusContentColor
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** First-launch setup of local Linux; independent Linux defaults to Debian. */
@Composable
fun FullScreenLocalToolsInstaller(
    authPreferences: AuthPreferences,
    onSkip: () -> Unit,
    checkingLinuxState: MutableState<Boolean> = remember { mutableStateOf(false) },
    onComplete: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val debian = LinuxTerminalRuntime.DEBIAN
    val linuxStates by LinuxEnvironmentManager.states.collectAsState()
    val linuxAvailable = remember(context) { LinuxEnvironmentManager.supported(context) }

    val preferred = remember(context) {
        RuntimeEnvironments.independentDistro(RuntimeEnvironments.current(context)) ?: debian
    }
    var selectedDistroName by rememberSaveable { mutableStateOf(preferred.name) }
    val selectedDistro = LinuxTerminalRuntime.entries.firstOrNull { it.name == selectedDistroName } ?: debian
    val distroOptions = onboardingLinuxChoices(preferred)
    val busyLinuxDistro = distroOptions.firstOrNull { linuxStates[it]?.phase?.busy == true }
    val targetDistro = busyLinuxDistro ?: selectedDistro
    val targetStatus = linuxStates[targetDistro]
    val targetInstalled = remember(context, targetDistro, targetStatus) {
        LinuxEnvironmentManager.installed(context, targetDistro)
    }
    val linuxInstalling = busyLinuxDistro != null
    val linuxCancellable = busyLinuxDistro?.let { linuxStates[it]?.phase?.cancellable == true } == true
    var imageSourcePref by remember(context) {
        mutableStateOf(LinuxEnvironmentManager.imageSourcePreference(context))
    }
    var checkingLinux by checkingLinuxState
    var linuxError by remember { mutableStateOf<String?>(null) }
    val missingLinux = stringResource(R.string.linux_independent_install)
    val unsupportedArchMessage = stringResource(R.string.linux_installer_unsupported_arch)

    val isInstalling = linuxInstalling || checkingLinux

    val activity = (context as? android.app.Activity)
        ?: ((context as? android.content.ContextWrapper)?.baseContext as? android.app.Activity)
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

    var showGuide by remember { mutableStateOf(false) }
    var showHardware by remember { mutableStateOf(false) }

    fun installSelected() {
        if (linuxInstalling) {
            val running = busyLinuxDistro
            if (linuxCancellable && running != null) LinuxEnvironmentManager.cancel(running)
            return
        }
        if (!linuxAvailable) {
            linuxError = unsupportedArchMessage
            return
        }
        val distro = selectedDistro
        val distroInstalled = LinuxEnvironmentManager.installed(context, distro)
        linuxError = null
        when {
            !distroInstalled -> LinuxEnvironmentManager.start(context, distro)
            !checkingLinux -> {
                checkingLinux = true
                scope.launch {
                    try {
                        withContext(Dispatchers.IO) {
                            when (val health = RuntimeEnvironments.independentLinux(context, distro).health()) {
                                RuntimeEnvironmentHealth.Available -> Unit
                                RuntimeEnvironmentHealth.Missing -> error(missingLinux)
                                is RuntimeEnvironmentHealth.Unavailable -> error(health.reason)
                            }
                            authPreferences.setEnvironmentType(RuntimeEnvironments.independentSelection(distro))
                            authPreferences.applyLocalRuntimeUrls()
                            AcpPreferences.get(context).selectIfUnset(AgentKind.AGY, "acp")
                        }
                        onComplete()
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        linuxError = failure.message ?: failure.javaClass.simpleName
                    } finally {
                        checkingLinux = false
                    }
                }
            }
        }
    }

    val canSkipTop = !linuxInstalling && !checkingLinux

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
                        minHeight = AgclioDesign.sizes.touchTarget,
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
                verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)
            ) {
                PrimaryButton(
                    text = stringResource(
                        when {
                            checkingLinux -> R.string.bridge_ui_checking
                            linuxCancellable -> R.string.accounts_ui_cancel
                            linuxInstalling -> R.string.linux_maintenance_working
                            targetInstalled -> R.string.settings_start_using
                            targetStatus?.phase in setOf(LinuxInstallPhase.FAILED, LinuxInstallPhase.CANCELLED) ->
                                R.string.checkpoint_restore_sheet_try_again
                            else -> R.string.linux_independent_install
                        }
                    ),
                    icon = if (linuxCancellable) DsRoundedIcons.Stop else DsRoundedIcons.Download,
                    enabled = linuxAvailable && !checkingLinux && (!linuxInstalling || linuxCancellable),
                    onClick = { installSelected() }
                )
                if (!checkingLinux) SecondaryButton(
                    stringResource(if (linuxInstalling) R.string.settings_continue_background else R.string.settings_skip_for_now),
                    onClick = onSkip
                )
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
            Icon(
                imageVector = DsRoundedIcons.Runtime,
                contentDescription = null,
                tint = DsRoundedIcons.foreground(),
                modifier = Modifier.size(48.dp)
            )
            Spacer(modifier = Modifier.height(AgclioDesign.spacing.lg))
            Text(
                text = stringResource(R.string.full_screen_local_tools_installer_set_up_your_linux_environment),
                style = AgclioDesign.typography.pageTitle,
                color = MaterialTheme.colorScheme.onSurface,
                textAlign = TextAlign.Center
            )
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = stringResource(R.string.full_screen_local_tools_installer_agclio_runs_its_terminal_ide_and_agents),
                style = AgclioDesign.typography.rowSubtitle,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(horizontal = 8.dp)
            )
            Spacer(modifier = Modifier.height(AgclioDesign.spacing.lg))

            Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)) {
                if (linuxAvailable) {
                    Column(Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)) {
                        distroOptions.forEach { distro ->
                            val status = linuxStates[distro]
                            val hasSelectionError = selectedDistro == distro && linuxError != null
                            val selectionErrorSummary = if (hasSelectionError) {
                                if (linuxError == unsupportedArchMessage) unsupportedArchMessage
                                else stringResource(R.string.linux_installer_check_failed_summary)
                            } else null
                            SourceOption(
                                icon = DsRoundedIcons.Runtime,
                                title = distro.title,
                                leading = { LinuxDistroBrandLogo(distro.name) },
                                tag = if (distro == debian) {
                                    stringResource(
                                        R.string.linux_independent_recommended_tag,
                                        stringResource(R.string.linux_independent_no_root)
                                    )
                                } else {
                                    stringResource(R.string.linux_independent_no_root)
                                },
                                description = when (status?.phase) {
                                    LinuxInstallPhase.READY -> selectionErrorSummary ?: stringResource(R.string.settings_start_using)
                                    LinuxInstallPhase.CANCELLED -> stringResource(R.string.linux_independent_cancelled)
                                    else -> linuxInstallLabel(
                                        status,
                                        fallback = selectionErrorSummary
                                            ?: stringResource(R.string.linux_independent_setup_description)
                                    )
                                },
                                selected = targetDistro == distro,
                                onClick = {
                                    if (!checkingLinux && !linuxInstalling) {
                                        linuxError = null
                                        selectedDistroName = distro.name
                                    }
                                },
                                extra = {
                                    if (status?.phase?.busy == true) {
                                        val busyLabel = linuxInstallLabel(
                                            status,
                                            fallback = stringResource(R.string.linux_independent_setup_description)
                                        )
                                        ComponentTransferProgress(
                                            label = busyLabel,
                                            downloaded = if (status.phase == LinuxInstallPhase.DOWNLOADING) status.downloadedBytes else null,
                                            total = if (status.phase == LinuxInstallPhase.DOWNLOADING) status.totalBytes else null,
                                            progress = if (status.phase == LinuxInstallPhase.DOWNLOADING && status.percent > 0) {
                                                (status.percent / 100f).coerceIn(0f, 1f)
                                            } else null,
                                            processingLabel = if (status.phase != LinuxInstallPhase.DOWNLOADING) busyLabel else null,
                                            modifier = Modifier.padding(bottom = AgclioDesign.spacing.md)
                                        )
                                    }
                                    val rawErr = if (selectedDistro == distro) linuxError else null
                                    if (rawErr != null && rawErr != unsupportedArchMessage) {
                                        var errExpanded by remember { mutableStateOf(false) }
                                        DsDisclosureHeader(
                                            title = stringResource(R.string.shared_tools_error_details_title),
                                            expanded = errExpanded,
                                            onToggle = { errExpanded = !errExpanded },
                                            compact = true
                                        )
                                        DsExpandableContent(expanded = errExpanded) {
                                            Mono(rawErr)
                                        }
                                    }
                                }
                            )
                        }
                    }
                    if (!targetInstalled) {
                        LinuxImageSourceSelectorCard(
                            distro = targetDistro,
                            selected = imageSourcePref,
                            enabled = !checkingLinux && !linuxInstalling,
                            onImportLocalArchive = { distro, uri ->
                                linuxError = null
                                LinuxEnvironmentManager.importLocalArchive(context, distro, uri)
                            },
                            onSelect = { pref ->
                                imageSourcePref = pref
                                LinuxEnvironmentManager.setImageSourcePreference(context, pref)
                            },
                        )
                    }
                }
                SourceOption(
                    icon = DsRoundedIcons.Terminal,
                    title = stringResource(R.string.root_ubuntu_onboarding_title),
                    tag = stringResource(R.string.root_ubuntu_onboarding_rooted_only),
                    description = stringResource(R.string.root_ubuntu_onboarding_description),
                    selected = false,
                    selectable = false,
                    onClick = {
                        RootUbuntuActivity.open(context)
                    }
                )
            }

            Spacer(modifier = Modifier.height(AgclioDesign.spacing.lg))
            FeatureGuideRow(
                title = stringResource(R.string.linux_install_guide_title),
                subtitle = stringResource(R.string.linux_install_guide_subtitle),
                onClick = { showGuide = true }
            )
            DsDisclosureHeader(
                title = stringResource(R.string.local_tools_install_dialog_device_hardware_capabilities),
                expanded = showHardware,
                onToggle = { showHardware = !showHardware },
                compact = true
            )
            DsExpandableContent(expanded = showHardware) { InstallerHardwareInfo() }
            Spacer(modifier = Modifier.height(AgclioDesign.spacing.lg))
        }
    }

    if (showGuide) FeatureGuideDialog(
        title = stringResource(R.string.linux_install_guide_title),
        onDismiss = { showGuide = false }
    ) {
        FeatureGuideSection(
            stringResource(R.string.linux_guide_mode_title),
            stringResource(R.string.linux_guide_independent)
        )
        FeatureGuideSection(
            stringResource(R.string.linux_guide_get_started),
            stringResource(R.string.linux_guide_components)
        )
    }
}

@Composable
internal fun linuxImageSourceLabel(preference: LinuxImageSourcePreference): String = stringResource(
    when (preference) {
        LinuxImageSourcePreference.AUTO -> R.string.linux_image_source_auto
        LinuxImageSourcePreference.ALIYUN -> R.string.linux_image_source_aliyun
        LinuxImageSourcePreference.HUAWEI_CLOUD -> R.string.linux_image_source_huawei
        LinuxImageSourcePreference.TSINGHUA -> R.string.linux_image_source_tsinghua
        LinuxImageSourcePreference.BFSU -> R.string.linux_image_source_bfsu
        LinuxImageSourcePreference.DOCKER_HUB -> R.string.linux_image_source_docker_hub
        LinuxImageSourcePreference.GCR -> R.string.linux_image_source_gcr
        LinuxImageSourcePreference.CANONICAL -> R.string.linux_image_source_canonical
        LinuxImageSourcePreference.LINUX_CONTAINERS -> R.string.linux_image_source_lxc
    }
)

@Composable
internal fun LinuxImageSourceSelectorCard(
    distro: LinuxTerminalRuntime,
    selected: LinuxImageSourcePreference,
    enabled: Boolean,
    onSelect: (LinuxImageSourcePreference) -> Unit,
    modifier: Modifier = Modifier,
    onImportLocalArchive: ((LinuxTerminalRuntime, android.net.Uri) -> Unit)? = null,
) {
    var importDistro by rememberSaveable { mutableStateOf<LinuxTerminalRuntime?>(null) }
    val archivePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val target = importDistro
        importDistro = null
        if (target != null && uri != null) onImportLocalArchive?.invoke(target, uri)
    }
    val options = remember(distro) { LinuxEnvironmentManager.availableImageSources(distro) }
    val effectiveSelected = if (selected in options) selected else LinuxImageSourcePreference.AUTO
    var expanded by rememberSaveable(distro.name) { mutableStateOf(false) }

    DsGroupedCard(modifier = modifier.fillMaxWidth()) {
        DsSettingsRow(
            title = stringResource(R.string.linux_image_source_title),
            subtitle = linuxImageSourceLabel(effectiveSelected),
            icon = DsRoundedIcons.Download,
            enabled = enabled,
            expanded = expanded && enabled,
            onClick = { if (enabled) expanded = !expanded },
        )
        DsExpandableContent(expanded = expanded && enabled) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .selectableGroup(),
            ) {
                options.forEach { option ->
                    val isSelected = option == effectiveSelected
                    DsHairlineDivider()
                    DsSettingsRow(
                        title = linuxImageSourceLabel(option),
                        modifier = Modifier.semantics { this.selected = isSelected },
                        subtitle = if (option == LinuxImageSourcePreference.AUTO) {
                            stringResource(R.string.linux_image_source_auto_subtitle)
                        } else null,
                        trailing = {
                            if (isSelected) {
                                Icon(
                                    imageVector = DsRoundedIcons.Check,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onSurface,
                                )
                            } else {
                                Spacer(Modifier.size(24.dp))
                            }
                        },
                        onClick = {
                            onSelect(option)
                            expanded = false
                        },
                    )
                }
                DsHairlineDivider()
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(
                            horizontal = AgclioDesign.spacing.lg,
                            vertical = AgclioDesign.spacing.sm,
                        ),
                ) {
                    Hint(stringResource(R.string.linux_image_source_verified_hint))
                }
            }
        }
        if (onImportLocalArchive != null) {
            DsHairlineDivider()
            DsSettingsRow(
                title = stringResource(R.string.linux_import_local_archive_title),
                subtitle = stringResource(R.string.linux_import_local_archive_subtitle),
                icon = DsRoundedIcons.Folder,
                enabled = enabled,
                onClick = {
                    importDistro = distro
                    archivePicker.launch(arrayOf("*/*"))
                },
            )
        }
    }
}

internal fun onboardingLinuxChoices(preferred: LinuxTerminalRuntime): List<LinuxTerminalRuntime> {
    val standard = listOf(LinuxTerminalRuntime.DEBIAN, LinuxTerminalRuntime.UBUNTU)
    val others = LinuxTerminalRuntime.entries.filterNot { it in standard }
    return if (preferred in standard) standard + others else listOf(preferred) + standard + (others - preferred)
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
                trailing = if (selectable) {
                    {
                        if (selected) Icon(DsRoundedIcons.Check, null, tint = MaterialTheme.colorScheme.onSurface)
                        else Spacer(Modifier.size(24.dp))
                    }
                } else null,
                showChevron = !selectable
            )
            Column(
                Modifier.fillMaxWidth().padding(
                    start = AgclioDesign.spacing.lg,
                    end = AgclioDesign.spacing.lg,
                    bottom = AgclioDesign.spacing.md
                ),
                verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs)
            ) {
                Hint(description)
            }
        }
        Column(Modifier.fillMaxWidth().padding(horizontal = AgclioDesign.spacing.md)) { extra() }
    }
}

@Composable
internal fun InstallerDetailRow(label: String, value: String, valueColor: Color = MaterialTheme.colorScheme.onSurface) {
    Row(modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        Text(
            label,
            style = AgclioDesign.typography.rowSubtitle,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f).padding(end = AgclioDesign.spacing.sm)
        )
        Text(
            value,
            style = AgclioDesign.typography.codeInline,
            color = valueColor,
            modifier = Modifier.weight(1f),
            textAlign = TextAlign.End
        )
    }
}

@Composable
internal fun InstallerHardwareInfo() {
    val hw = remember { LocalEnvironmentManager.getDeviceHardwareInfo() }
    DsGroupedCard {
        Column(Modifier.padding(AgclioDesign.spacing.md)) {
            DsSectionHeader(stringResource(R.string.local_tools_install_dialog_device_hardware_capabilities))
            InstallerDetailRow(stringResource(R.string.local_tools_install_dialog_arch), hw.arch)
            DsHairlineDivider()
            InstallerDetailRow(
                stringResource(R.string.local_tools_install_dialog_address_space),
                when (hw.vaBits) {
                    48 -> stringResource(R.string.local_tools_install_dialog_48_bit)
                    39 -> stringResource(R.string.local_tools_install_dialog_39_bit)
                    else -> "N/A"
                },
                dsStatusContentColor(
                    when (hw.vaBits) {
                        48 -> DsStatusTone.SUCCESS
                        39 -> DsStatusTone.WARNING
                        else -> DsStatusTone.NEUTRAL
                    }
                )
            )
            DsHairlineDivider()
            InstallerDetailRow(
                stringResource(R.string.local_tools_install_dialog_atomics),
                when (hw.hasAtomics) {
                    true -> stringResource(R.string.local_tools_install_dialog_supported)
                    false -> stringResource(R.string.claude_providers_page_none)
                    else -> "N/A"
                },
                dsStatusContentColor(
                    when (hw.hasAtomics) {
                        true -> DsStatusTone.SUCCESS
                        false -> DsStatusTone.DANGER
                        else -> DsStatusTone.NEUTRAL
                    }
                )
            )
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
        minHeight = AgclioDesign.sizes.touchTarget
    )
}

@Composable
private fun SecondaryButton(text: String, modifier: Modifier = Modifier.fillMaxWidth(), onClick: () -> Unit) {
    DsButton(
        text = text,
        onClick = onClick,
        kind = DsButtonKind.SECONDARY,
        modifier = modifier,
        minHeight = AgclioDesign.sizes.touchTarget
    )
}
