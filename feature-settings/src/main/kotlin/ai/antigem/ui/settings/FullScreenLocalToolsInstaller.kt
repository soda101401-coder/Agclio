package ai.antigem.ui.settings

import ai.antigem.ui.designsystem.DsRoundedIcons

import ai.antigem.core.resources.R
import ai.antigem.data.local.BootstrapSource
import ai.antigem.data.local.InstallMode
import ai.antigem.data.local.LocalEnvironmentManager
import ai.antigem.data.local.LocalInstallerState
import ai.antigem.data.local.RootfsMirror
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.theme.AntiGemDesign
import ai.antigem.theme.AppColors
import ai.antigem.theme.QuotaGreen
import ai.antigem.ui.designsystem.DsButton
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
import ai.antigem.ui.designsystem.DsProgress
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.dsGroupedCardColor
import ai.antigem.ui.designsystem.dsSoftSelectedFill
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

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

    val isInstalling = installerState is LocalInstallerState.Downloading ||
        installerState is LocalInstallerState.Extracting ||
        installerState is LocalInstallerState.Configuring ||
        installerState is LocalInstallerState.Verifying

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

    // 0: Auto GitHub, 1: Base minimum, 2: Local ZIP File
    var selectedSourceType by remember { mutableStateOf(0) }
    var selectedFileUri by remember { mutableStateOf<Uri?>(null) }
    val hasExistingEnv = remember { LocalEnvironmentManager.isTermuxInstalled(context) }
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
        when (selectedSourceType) {
            0 -> installFull()
            1 -> {
                lastMirror = null
                LocalEnvironmentManager.launchInstall(context, authPreferences, BootstrapSource.BaseMinimum)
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
        installerState !is LocalInstallerState.Success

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
                        contentColor = AppColors.textSecondary,
                        minHeight = 36.dp,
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
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                when (val state = installerState) {
                    is LocalInstallerState.Idle -> {
                        PrimaryButton(
                            text = when (selectedSourceType) {
                                0 -> stringResource(R.string.settings_install_full, LocalEnvironmentManager.ROOTFS_SIZE_LABEL)
                                1 -> stringResource(R.string.settings_install_minimal)
                                else -> if (selectedFileUri != null) stringResource(R.string.settings_install_zip) else stringResource(R.string.settings_choose_zip)
                            },
                            icon = DsRoundedIcons.Download,
                            onClick = { installSelected(fallbackToAuto = false) }
                        )
                        SecondaryButton(stringResource(R.string.settings_skip_for_now), onClick = onSkip)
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

                    is LocalInstallerState.Success -> PrimaryButton(stringResource(R.string.settings_start_using), DsRoundedIcons.Check, onComplete)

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
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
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
            Spacer(modifier = Modifier.height(28.dp))

            AnimatedContent(
                targetState = installerState::class,
                transitionSpec = { fadeIn(tween(220)) togetherWith fadeOut(tween(160)) },
                label = "installerBody"
            ) { _ ->
                when (val state = installerState) {
                    is LocalInstallerState.Idle -> SourcePicker(
                        selected = selectedSourceType,
                        selectedFileName = selectedFileUri?.toString()?.substringAfterLast("/"),
                        selectedMirror = selectedMirror,
                        hasExistingEnv = hasExistingEnv,
                        overwriteHomeFromZip = overwriteHomeFromZip,
                        onOverwriteHomeChange = { overwriteHomeFromZip = it },
                        onSelectMirror = { selectedMirror = it },
                        onSelect = { selectedSourceType = it },
                        onPickZip = { zipPickerLauncher.launch("*/*") },
                        onOpenChroot = { showChrootSetup = true }
                    )

                    is LocalInstallerState.Discovering -> InstallerCard {
                        DsLoadingRow(state.message)
                    }

                    is LocalInstallerState.AwaitingConfirmation -> {
                        val info = state.packageInfo
                        InstallerCard {
                            DetailRow(stringResource(R.string.full_screen_local_tools_installer_release), info.releaseTag)
                            DetailRow(stringResource(R.string.full_screen_local_tools_installer_architecture), info.arch, AppColors.primary)
                            DetailRow(stringResource(R.string.full_screen_local_tools_installer_download_size), info.sizeFormatted, QuotaGreen)
                            DsHairlineDivider(Modifier.padding(vertical = 10.dp))
                            Text(
                                text = info.url,
                                fontSize = 11.sp,
                                fontFamily = FontFamily.Monospace,
                                color = AppColors.textSecondary,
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
                        icon = Icons.Outlined.CheckCircle,
                        tone = DsStatusTone.SUCCESS
                    )

                    is LocalInstallerState.Error -> DsHintBanner(
                        text = state.errorMessage,
                        icon = Icons.Outlined.ErrorOutline,
                        tone = DsStatusTone.DANGER
                    )
                }
            }

            if (installerState is LocalInstallerState.Idle) {
                Spacer(modifier = Modifier.height(18.dp))
                DeviceInfoLine()
            }

            if (installerState !is LocalInstallerState.Idle && installerLogs.isNotEmpty()) {
                Spacer(modifier = Modifier.height(16.dp))
                InstallerLog(installerLogs, expanded = showLogs, onToggle = { showLogs = !showLogs })
            }
            Spacer(modifier = Modifier.height(24.dp))
        }
    }
}

@Composable
private fun InstallerHero(state: LocalInstallerState, mirrorChoice: Boolean = false) {
    val (icon, tint) = when (state) {
        is LocalInstallerState.Success -> DsRoundedIcons.Check to QuotaGreen
        is LocalInstallerState.Error -> Icons.Default.ErrorOutline to AppColors.danger
        else -> DsRoundedIcons.Terminal to AppColors.primary
    }
    val animatedTint by animateColorAsState(tint, label = "heroTint")
    Box(
        modifier = Modifier
            .size(76.dp)
            .clip(RoundedCornerShape(24.dp))
            .background(Brush.linearGradient(listOf(animatedTint, animatedTint.copy(alpha = 0.65f)))),
        contentAlignment = Alignment.Center
    ) {
        Icon(imageVector = icon, contentDescription = null, tint = Color.White, modifier = Modifier.size(38.dp))
    }
    Spacer(modifier = Modifier.height(22.dp))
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
        fontSize = 25.sp,
        fontWeight = FontWeight.Bold,
        color = AppColors.onBackground,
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
        fontSize = 14.sp,
        lineHeight = 20.sp,
        color = AppColors.textSecondary,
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
    onOpenChroot: () -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        SourceOption(
            icon = Icons.Outlined.CloudDownload,
            title = stringResource(R.string.settings_full_environment),
            tag = stringResource(R.string.settings_full_environment_size, LocalEnvironmentManager.ROOTFS_SIZE_LABEL),
            description = stringResource(R.string.settings_full_environment_desc),
            selected = selected == 0,
            onClick = { onSelect(0) }
        ) {
            AnimatedVisibility(visible = selected == 0) {
                Column(modifier = Modifier.padding(top = 12.dp)) {
                    MirrorChooser(selected = selectedMirror, onSelect = onSelectMirror)
                }
            }
        }
        SourceOption(
            icon = Icons.Outlined.Bolt,
            title = stringResource(R.string.settings_minimal_environment),
            tag = "~33 MB",
            description = stringResource(R.string.settings_minimal_environment_desc, LocalEnvironmentManager.getBootstrapArch()),
            selected = selected == 1,
            onClick = { onSelect(1) }
        )
        SourceOption(
            icon = Icons.Outlined.Storage,
            title = "Ubuntu chroot（root）",
            tag = "已 root 的手机 · Magisk / KernelSU / APatch",
            description = "真正的 Ubuntu，代替 Agclio 的内置环境：apt、glibc、sudo。会打开它自己的设置页：版本、位置、用户、软件包，或本机已有的安装。",
            selected = false,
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
            AnimatedVisibility(visible = selected == 2) {
                Column(modifier = Modifier.padding(top = 12.dp)) {
                    DsButton(
                        text = if (selectedFileName != null) stringResource(R.string.full_screen_local_tools_installer_choose_another_file) else stringResource(R.string.full_screen_local_tools_installer_choose_file),
                        kind = DsButtonKind.OUTLINE,
                        modifier = Modifier.fillMaxWidth(),
                        onClick = onPickZip
                    )
                    if (selectedFileName != null) {
                        Text(
                            text = selectedFileName,
                            fontSize = 12.sp,
                            fontFamily = FontFamily.Monospace,
                            color = QuotaGreen,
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
                                fontSize = 12.sp,
                                color = AppColors.textSecondary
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
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
        LocalEnvironmentManager.ROOTFS_MIRRORS.forEach { mirror ->
            val isSelected = mirror == selected
            Surface(
                onClick = { onSelect(mirror) },
                shape = RoundedCornerShape(AntiGemDesign.radii.md),
                color = if (isSelected) dsSoftSelectedFill() else dsGroupedCardColor(),
                border = BorderStroke(1.dp, if (isSelected) MaterialTheme.colorScheme.onSurface.copy(alpha = 0.35f) else AppColors.border.copy(alpha = 0.6f)),
                modifier = Modifier.weight(1f)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(start = 12.dp)) {
                    Text(
                        text = mirror.label,
                        fontSize = 13.sp,
                        fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    DsIconButton(
                        icon = DsRoundedIcons.External,
                        label = stringResource(R.string.full_screen_local_tools_installer_open_the_download_page, mirror.label.toString()),
                        iconSize = 16.dp,
                        onClick = { runCatching { uriHandler.openUri(LocalEnvironmentManager.rootfsPage(mirror)) } }
                    )
                }
            }
        }
    }
}

@Composable
private fun SourceOption(
    icon: ImageVector,
    title: String,
    tag: String?,
    description: String,
    selected: Boolean,
    onClick: () -> Unit,
    extra: @Composable ColumnScope.() -> Unit = {}
) {
    val borderColor by animateColorAsState(
        if (selected) MaterialTheme.colorScheme.onSurface.copy(alpha = 0.35f) else AppColors.border.copy(alpha = 0.6f),
        label = "optionBorder"
    )
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(AntiGemDesign.radii.cardGroup),
        color = if (selected) dsSoftSelectedFill() else dsGroupedCardColor(),
        border = BorderStroke(if (selected) 1.5.dp else 1.dp, borderColor),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.Top) {
                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .clip(CircleShape)
                        .background((if (selected) AppColors.primary else AppColors.textSecondary).copy(alpha = 0.12f)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = icon,
                        contentDescription = null,
                        tint = if (selected) AppColors.primary else AppColors.textSecondary,
                        modifier = Modifier.size(20.dp)
                    )
                }
                Spacer(modifier = Modifier.width(14.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(title, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = AppColors.onBackground)
                    if (tag != null) {
                        Text(tag, fontSize = 12.sp, fontWeight = FontWeight.Medium, color = if (selected) AppColors.primary else AppColors.textSecondary)
                    }
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(description, fontSize = 12.5.sp, lineHeight = 17.sp, color = AppColors.textSecondary)
                }
                Spacer(modifier = Modifier.width(10.dp))
                Box(
                    modifier = Modifier
                        .size(22.dp)
                        .clip(CircleShape)
                        .then(
                            if (selected) Modifier.background(AppColors.primary)
                            else Modifier.border(1.5.dp, AppColors.border, CircleShape)
                        ),
                    contentAlignment = Alignment.Center
                ) {
                    if (selected) {
                        Icon(DsRoundedIcons.Check, contentDescription = stringResource(R.string.project_picker_bottom_sheet_selected), tint = Color.White, modifier = Modifier.size(14.dp))
                    }
                }
            }
            extra()
        }
    }
}

@Composable
private fun InstallSteps(state: LocalInstallerState) {
    val active = when (state) {
        is LocalInstallerState.Downloading -> 0
        is LocalInstallerState.Extracting -> 1
        is LocalInstallerState.Configuring -> 2
        is LocalInstallerState.Verifying -> 3
        else -> 4
    }
    val titles = listOf("下载", "解压文件", "配置 shell", "校验")
    InstallerCard {
        titles.forEachIndexed { i, title ->
            StepRow(index = i, title = title, done = i < active, current = i == active, last = i == titles.lastIndex) {
                when (state) {
                    is LocalInstallerState.Downloading -> {
                        StepProgress(state.progressFraction)
                        Row(modifier = Modifier.fillMaxWidth().padding(top = 6.dp)) {
                            Text(
                                stringResource(R.string.agent_question_panel_of, (LocalEnvironmentManager.formatFileSize(state.bytesDownloaded)).toString(), (LocalEnvironmentManager.formatFileSize(state.totalBytes)).toString()),
                                fontSize = 12.sp,
                                color = AppColors.textSecondary,
                                modifier = Modifier.weight(1f)
                            )
                            Text(state.speedText, fontSize = 12.sp, color = AppColors.textSecondary)
                        }
                    }
                    is LocalInstallerState.Extracting -> {
                        StepProgress(state.progressFraction)
                        StepDetail(state.currentFileName, mono = true)
                    }
                    is LocalInstallerState.Configuring -> {
                        StepProgress(state.progressFraction)
                        StepDetail(state.stepDescription)
                    }
                    is LocalInstallerState.Verifying -> StepDetail("Running: ${state.testName}", mono = true)
                    else -> {}
                }
            }
        }
    }
}

@Composable
private fun StepRow(
    index: Int,
    title: String,
    done: Boolean,
    current: Boolean,
    last: Boolean,
    detail: @Composable ColumnScope.() -> Unit
) {
    Row(modifier = Modifier.fillMaxWidth().height(IntrinsicSize.Min)) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Box(
                modifier = Modifier
                    .size(26.dp)
                    .clip(CircleShape)
                    .background(
                        when {
                            done -> QuotaGreen
                            current -> AppColors.primary
                            else -> AppColors.fill
                        }
                    ),
                contentAlignment = Alignment.Center
            ) {
                when {
                    done -> Icon(DsRoundedIcons.Check, contentDescription = null, tint = Color.White, modifier = Modifier.size(15.dp))
                    current -> CircularProgressIndicator(color = Color.White, strokeWidth = 2.dp, modifier = Modifier.size(14.dp))
                    else -> Text("${index + 1}", fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = AppColors.textSecondary)
                }
            }
            if (!last) {
                Box(
                    modifier = Modifier
                        .width(2.dp)
                        .weight(1f)
                        .padding(vertical = 3.dp)
                        .background(if (done) QuotaGreen.copy(alpha = 0.6f) else AppColors.border.copy(alpha = 0.6f))
                )
            }
        }
        Spacer(modifier = Modifier.width(14.dp))
        Column(
            modifier = Modifier
                .weight(1f)
                .padding(top = 3.dp, bottom = if (last) 0.dp else 18.dp)
        ) {
            Text(
                text = title,
                fontSize = 14.5.sp,
                fontWeight = if (current) FontWeight.SemiBold else FontWeight.Medium,
                color = if (done || current) AppColors.onBackground else AppColors.textSecondary
            )
            if (current) {
                Spacer(modifier = Modifier.height(8.dp))
                detail()
            }
        }
    }
}

@Composable
private fun StepProgress(fraction: Float) {
    val animated by animateFloatAsState(fraction, animationSpec = tween(300, easing = LinearEasing), label = "stepProgress")
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        DsProgress(progress = animated, modifier = Modifier.weight(1f))
        Text("${(fraction * 100).toInt()}%", fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onSurface)
    }
}

@Composable
private fun StepDetail(text: String, mono: Boolean = false) {
    Text(
        text = text,
        fontSize = 12.sp,
        fontFamily = if (mono) FontFamily.Monospace else FontFamily.Default,
        color = AppColors.textSecondary,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier.padding(top = 6.dp)
    )
}

@Composable
private fun InstallerCard(content: @Composable ColumnScope.() -> Unit) {
    DsGroupedCard {
        Column(modifier = Modifier.padding(18.dp), content = content)
    }
}

@Composable
private fun DetailRow(label: String, value: String, valueColor: Color = AppColors.onBackground) {
    Row(modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        Text(label, fontSize = 13.sp, color = AppColors.textSecondary, modifier = Modifier.weight(1f))
        Text(value, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, fontFamily = FontFamily.Monospace, color = valueColor)
    }
}

@Composable
private fun DeviceInfoLine() {
    val hw = remember { LocalEnvironmentManager.getDeviceHardwareInfo() }
    val va = when (hw.vaBits) {
        48 -> "48 位地址空间" to QuotaGreen
        39 -> "39 位地址空间" to AppColors.warning
        else -> null
    }
    val atomics = when (hw.hasAtomics) {
        true -> "LSE 原子操作" to QuotaGreen
        false -> "无 LSE 原子操作" to AppColors.danger
        else -> null
    }
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(DsRoundedIcons.Memory, contentDescription = null, tint = AppColors.textSecondary, modifier = Modifier.size(14.dp))
        Spacer(modifier = Modifier.width(6.dp))
        Text(hw.arch, fontSize = 12.sp, fontFamily = FontFamily.Monospace, color = AppColors.textSecondary)
        listOfNotNull(va, atomics).forEach { (label, color) ->
            Text("  ·  ", fontSize = 12.sp, color = AppColors.textSecondary)
            Box(modifier = Modifier.size(6.dp).clip(CircleShape).background(color))
            Spacer(modifier = Modifier.width(5.dp))
            Text(label, fontSize = 12.sp, color = AppColors.textSecondary)
        }
    }
}

@Composable
private fun InstallerLog(lines: List<String>, expanded: Boolean, onToggle: () -> Unit) {
    val listState = rememberLazyListState()
    LaunchedEffect(lines.size, expanded) {
        if (expanded && lines.isNotEmpty()) listState.animateScrollToItem(lines.size - 1)
    }
    Column(modifier = Modifier.fillMaxWidth()) {
        DsDisclosureHeader(
            title = if (expanded) stringResource(R.string.full_screen_local_tools_installer_hide_details) else stringResource(R.string.full_screen_local_tools_installer_show_details),
            expanded = expanded,
            onToggle = onToggle,
            compact = true
        )
        DsExpandableContent(expanded = expanded) {
            LazyColumn(
                state = listState,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 6.dp)
                    .heightIn(min = 80.dp, max = 220.dp)
                    .clip(RoundedCornerShape(AntiGemDesign.radii.md))
                    .background(AppColors.terminalBg)
                    .padding(12.dp)
            ) {
                items(lines) { line ->
                    Text(
                        text = line,
                        fontSize = 10.5.sp,
                        fontFamily = FontFamily.Monospace,
                        lineHeight = 14.sp,
                        color = when {
                            line.contains("⚠") || line.contains("Fail") || line.contains("Error") -> AppColors.danger
                            line.contains("✓") || line.contains("Success") || line.contains("ready") || line.contains("Extracted") -> QuotaGreen
                            else -> AppColors.editorText
                        }
                    )
                }
            }
        }
    }
}

@Composable
private fun PrimaryButton(text: String, icon: ImageVector?, onClick: () -> Unit) {
    DsButton(
        text = text,
        onClick = onClick,
        kind = DsButtonKind.PRIMARY,
        leadingIcon = icon,
        modifier = Modifier.fillMaxWidth(),
        minHeight = 50.dp
    )
}

@Composable
private fun SecondaryButton(text: String, modifier: Modifier = Modifier.fillMaxWidth(), onClick: () -> Unit) {
    DsButton(
        text = text,
        onClick = onClick,
        kind = DsButtonKind.OUTLINE,
        modifier = modifier,
        minHeight = 46.dp
    )
}
