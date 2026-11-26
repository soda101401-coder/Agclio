package ai.antigem.ui.settings

import ai.antigem.core.resources.R
import androidx.compose.ui.res.stringResource
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.*
import androidx.compose.animation.core.*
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
import androidx.compose.material.icons.filled.*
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
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ai.antigem.data.local.BootstrapSource
import ai.antigem.data.local.InstallMode
import ai.antigem.data.local.LocalEnvironmentManager
import ai.antigem.data.local.LocalInstallerState
import ai.antigem.data.local.RootfsMirror
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.theme.*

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

    // the screen stays on while installing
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
    // the rooted Ubuntu chroot has its own full-page setup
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
    // the site of the last full-rootfs download started here; null when the last install was something else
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

    Surface(modifier = Modifier.fillMaxSize(), color = AppColors.background) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
        ) {
            // top: skip
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp)
                    .padding(horizontal = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.End
            ) {
                if (canSkipTop) {
                    TextButton(onClick = onSkip, colors = ButtonDefaults.textButtonColors(contentColor = AppColors.textSecondary)) {
                        Text(stringResource(R.string.agent_question_panel_skip), fontSize = 14.sp, fontWeight = FontWeight.Medium)
                    }
                }
            }

            Column(
                modifier = Modifier
                    .weight(1f)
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
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                CircularProgressIndicator(color = AppColors.primary, strokeWidth = 2.5.dp, modifier = Modifier.size(22.dp))
                                Spacer(modifier = Modifier.width(14.dp))
                                Text(state.message, fontSize = 14.sp, color = AppColors.onBackground)
                            }
                        }

                        is LocalInstallerState.AwaitingConfirmation -> {
                            val info = state.packageInfo
                            InstallerCard {
                                DetailRow(stringResource(R.string.full_screen_local_tools_installer_release), info.releaseTag)
                                DetailRow(stringResource(R.string.full_screen_local_tools_installer_architecture), info.arch, AppColors.primary)
                                DetailRow(stringResource(R.string.full_screen_local_tools_installer_download_size), info.sizeFormatted, QuotaGreen)
                                HorizontalDivider(
                                    modifier = Modifier.padding(vertical = 10.dp),
                                    color = AppColors.border.copy(alpha = 0.5f)
                                )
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

                        is LocalInstallerState.Success -> InstallerCard(tint = QuotaGreen) {
                            Text(
                                text = stringResource(R.string.full_screen_local_tools_installer_the_terminal_the_ide_backend_and_the),
                                fontSize = 13.5.sp,
                                lineHeight = 19.sp,
                                color = AppColors.onBackground
                            )
                        }

                        is LocalInstallerState.Error -> InstallerCard(tint = AppColors.danger) {
                            Text(
                                text = state.errorMessage,
                                fontSize = 13.sp,
                                lineHeight = 18.sp,
                                color = AppColors.onBackground
                            )
                        }
                    }
                }

                if (installerState is LocalInstallerState.Idle) {
                    Spacer(modifier = Modifier.height(18.dp))
                    DeviceInfoLine()
                }

                // details (installer log)
                if (installerState !is LocalInstallerState.Idle && installerLogs.isNotEmpty()) {
                    Spacer(modifier = Modifier.height(16.dp))
                    InstallerLog(installerLogs, expanded = showLogs, onToggle = { showLogs = !showLogs })
                }
                Spacer(modifier = Modifier.height(24.dp))
            }

            // actions, pinned at the bottom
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
                            icon = Icons.Default.Download,
                            onClick = { installSelected(fallbackToAuto = false) }
                        )
                        SecondaryButton(stringResource(R.string.settings_skip_for_now), onClick = onSkip)
                    }

                    is LocalInstallerState.AwaitingConfirmation -> {
                        PrimaryButton(
                            text = stringResource(R.string.settings_confirm_install),
                            icon = Icons.Default.Download,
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

                    is LocalInstallerState.Success -> PrimaryButton(stringResource(R.string.settings_start_using), Icons.Default.Check, onComplete)

                    is LocalInstallerState.Error -> {
                        val failedMirror = lastMirror
                        if (failedMirror != null) {
                            // the full rootfs download failed: try the same site again or switch to the other one
                            MirrorChooser(selected = selectedMirror, onSelect = { selectedMirror = it })
                            if (selectedMirror == failedMirror) {
                                PrimaryButton(stringResource(R.string.settings_retry_mirror, selectedMirror.label), Icons.Default.Refresh) { installFull() }
                            } else {
                                PrimaryButton(stringResource(R.string.settings_download_mirror, selectedMirror.label), Icons.Default.Download) { installFull() }
                            }
                        } else {
                            PrimaryButton(stringResource(R.string.checkpoint_restore_sheet_try_again), Icons.Default.Refresh) { installSelected(fallbackToAuto = true) }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            SecondaryButton(stringResource(R.string.settings_change_source), Modifier.weight(1f)) { LocalEnvironmentManager.resetState() }
                            SecondaryButton("Skip", Modifier.weight(1f), onSkip)
                        }
                    }
                }
            }
        }
    }
}

// ------------------------------------------------------------------ pieces

@Composable
private fun InstallerHero(state: LocalInstallerState, mirrorChoice: Boolean = false) {
    val (icon, tint) = when (state) {
        is LocalInstallerState.Success -> Icons.Default.Check to QuotaGreen
        is LocalInstallerState.Error -> Icons.Default.ErrorOutline to AppColors.danger
        else -> Icons.Outlined.Terminal to AppColors.primary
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
                // one download site for this CPU (x86_64: GitHub)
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
            description = "真正的 Ubuntu，代替 AntiGem 的内置环境：apt、glibc、sudo。会打开它自己的设置页：版本、位置、用户、软件包，或本机已有的安装。",
            selected = false,
            onClick = onOpenChroot
        )
        SourceOption(
            icon = Icons.Outlined.FolderOpen,
            title = stringResource(R.string.settings_zip_environment),
            tag = null,
            description = stringResource(R.string.settings_zip_environment_desc),
            selected = selected == 2,
            onClick = { onSelect(2) }
        ) {
            AnimatedVisibility(visible = selected == 2) {
                Column(modifier = Modifier.padding(top = 12.dp)) {
                    OutlinedButton(
                        onClick = onPickZip,
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(if (selectedFileName != null) stringResource(R.string.full_screen_local_tools_installer_choose_another_file) else stringResource(R.string.full_screen_local_tools_installer_choose_file), fontSize = 13.5.sp)
                    }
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
                            Checkbox(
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

/**
 * GitHub | Hugging Face: where the full rootfs is downloaded from (the same zip on both). The ↗ on each opens that
 * site's page, where the zip can be downloaded by hand and installed with stringResource(R.string.settings_zip_environment).
 */
@Composable
private fun MirrorChooser(selected: RootfsMirror, onSelect: (RootfsMirror) -> Unit) {
    val uriHandler = LocalUriHandler.current
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
        LocalEnvironmentManager.ROOTFS_MIRRORS.forEach { mirror ->
            val isSelected = mirror == selected
            Surface(
                onClick = { onSelect(mirror) },
                shape = RoundedCornerShape(12.dp),
                color = if (isSelected) AppColors.primary.copy(alpha = 0.12f) else AppColors.card,
                border = BorderStroke(1.dp, if (isSelected) AppColors.primary else AppColors.border.copy(alpha = 0.6f)),
                modifier = Modifier.weight(1f)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(start = 12.dp)) {
                    Text(
                        text = mirror.label,
                        fontSize = 13.sp,
                        fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                        color = if (isSelected) AppColors.primary else AppColors.onBackground,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    IconButton(
                        onClick = { runCatching { uriHandler.openUri(LocalEnvironmentManager.rootfsPage(mirror)) } },
                        modifier = Modifier.size(36.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.OpenInNew,
                            contentDescription = stringResource(R.string.full_screen_local_tools_installer_open_the_download_page, mirror.label.toString()),
                            tint = if (isSelected) AppColors.primary else AppColors.textSecondary,
                            modifier = Modifier.size(16.dp)
                        )
                    }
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
        if (selected) AppColors.primary else AppColors.border.copy(alpha = 0.6f),
        label = "optionBorder"
    )
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(18.dp),
        color = if (selected) AppColors.primary.copy(alpha = 0.06f) else AppColors.card,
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
                // selection mark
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
                        Icon(Icons.Default.Check, contentDescription = stringResource(R.string.project_picker_bottom_sheet_selected), tint = Color.White, modifier = Modifier.size(14.dp))
                    }
                }
            }
            extra()
        }
    }
}

/** Download → Extract → Configure → Verify; the active step shows its progress and detail. */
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
                    done -> Icon(Icons.Default.Check, contentDescription = null, tint = Color.White, modifier = Modifier.size(15.dp))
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
    Row(verticalAlignment = Alignment.CenterVertically) {
        LinearProgressIndicator(
            progress = { animated },
            modifier = Modifier
                .weight(1f)
                .height(6.dp)
                .clip(RoundedCornerShape(3.dp)),
            color = AppColors.primary,
            trackColor = AppColors.fill
        )
        Spacer(modifier = Modifier.width(10.dp))
        Text("${(fraction * 100).toInt()}%", fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = AppColors.primary)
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
private fun InstallerCard(tint: Color? = null, content: @Composable ColumnScope.() -> Unit) {
    Surface(
        shape = RoundedCornerShape(20.dp),
        color = tint?.copy(alpha = 0.08f) ?: AppColors.card,
        border = BorderStroke(1.dp, tint?.copy(alpha = 0.35f) ?: AppColors.border.copy(alpha = 0.6f)),
        modifier = Modifier.fillMaxWidth()
    ) {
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

/** This device's CPU facts, in one quiet line (they decide which archive fits). */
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
        Icon(Icons.Outlined.Memory, contentDescription = null, tint = AppColors.textSecondary, modifier = Modifier.size(14.dp))
        Spacer(modifier = Modifier.width(6.dp))
        Text(hw.arch, fontSize = 12.sp, fontFamily = FontFamily.Monospace, color = AppColors.textSecondary)
        listOfNotNull(va, atomics).forEach { (label, color) ->
            Text("  ·  ", fontSize = 12.sp, color = AppColors.textSecondary)
            Box(
                modifier = Modifier
                    .size(6.dp)
                    .clip(CircleShape)
                    .background(color)
            )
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
        Row(
            modifier = Modifier
                .clip(RoundedCornerShape(10.dp))
                .clickable(onClick = onToggle)
                .padding(horizontal = 8.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(if (expanded) stringResource(R.string.full_screen_local_tools_installer_hide_details) else stringResource(R.string.full_screen_local_tools_installer_show_details), fontSize = 13.sp, fontWeight = FontWeight.Medium, color = AppColors.textSecondary)
            Icon(
                imageVector = if (expanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                contentDescription = null,
                tint = AppColors.textSecondary,
                modifier = Modifier.size(18.dp)
            )
        }
        AnimatedVisibility(visible = expanded) {
            LazyColumn(
                state = listState,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 6.dp)
                    .heightIn(min = 80.dp, max = 220.dp)
                    .clip(RoundedCornerShape(14.dp))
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
    Button(
        onClick = onClick,
        modifier = Modifier
            .fillMaxWidth()
            .height(54.dp),
        shape = RoundedCornerShape(16.dp),
        colors = ButtonDefaults.buttonColors(containerColor = AppColors.primary, contentColor = Color.White)
    ) {
        if (icon != null) {
            Icon(icon, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(modifier = Modifier.width(8.dp))
        }
        Text(text, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
private fun SecondaryButton(text: String, modifier: Modifier = Modifier.fillMaxWidth(), onClick: () -> Unit) {
    OutlinedButton(
        onClick = onClick,
        modifier = modifier.height(48.dp),
        shape = RoundedCornerShape(16.dp),
        border = BorderStroke(1.dp, AppColors.border),
        colors = ButtonDefaults.outlinedButtonColors(contentColor = AppColors.onBackground)
    ) {
        Text(text, fontSize = 14.5.sp, fontWeight = FontWeight.Medium)
    }
}
