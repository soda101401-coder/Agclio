package ai.antigem.ui.settings

import ai.antigem.ui.designsystem.DsRoundedIcons

import ai.antigem.core.resources.R
import ai.antigem.data.local.BootstrapSource
import ai.antigem.data.local.InstallMode
import ai.antigem.data.local.LocalEnvironmentManager
import ai.antigem.data.local.LocalInstallerState
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.theme.AntiGemDesign
import ai.antigem.theme.AppColors
import ai.antigem.theme.QuotaGreen
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsCheckbox
import ai.antigem.ui.designsystem.DsDisclosureHeader
import ai.antigem.ui.designsystem.DsExpandableContent
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.ui.designsystem.DsProgress
import ai.antigem.ui.designsystem.DsRadioButton
import ai.antigem.ui.designsystem.DsStatusPill
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.dsGroupedCardColor
import ai.antigem.ui.designsystem.dsSoftSelectedFill
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.launch

@Composable
fun LocalToolsInstallDialog(
    authPreferences: AuthPreferences,
    onOpenTerminal: () -> Unit = {},
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val installerState by LocalEnvironmentManager.installerState.collectAsState()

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

    // 0: Auto GitHub, 1: Base Minimum, 2: Local ZIP File
    var selectedSourceType by remember { mutableStateOf(0) }
    var showChrootSetup by remember { mutableStateOf(false) }
    if (showChrootSetup) {
        ai.antigem.ui.settings.chroot.ChrootSetupDialog(
            onDismiss = { showChrootSetup = false },
            onDone = {
                showChrootSetup = false
                ai.antigem.data.local.chroot.ChrootManager.scope.launch {
                    ai.antigem.data.local.LocalServerManager.stopServerCompletely()
                    ai.antigem.data.local.LocalTerminalManager.closeAll()
                    ai.antigem.data.local.LocalServerManager.startServer(context, forceRestart = true)
                }
                onDismiss()
            }
        )
    }
    var selectedFileUri by remember { mutableStateOf<Uri?>(null) }
    val hasExistingEnv = remember { LocalEnvironmentManager.isTermuxInstalled(context) }
    var overwriteHomeFromZip by remember { mutableStateOf(false) }

    val zipPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.GetContent()
    ) { uri: Uri? ->
        if (uri != null) {
            selectedFileUri = uri
        }
    }

    Dialog(
        onDismissRequest = {
            if (installerState !is LocalInstallerState.Downloading && installerState !is LocalInstallerState.Extracting) {
                onDismiss()
            }
        },
        properties = DialogProperties(
            dismissOnBackPress = installerState !is LocalInstallerState.Downloading && installerState !is LocalInstallerState.Extracting,
            dismissOnClickOutside = false,
            usePlatformDefaultWidth = false
        )
    ) {
        Surface(
            shape = RoundedCornerShape(AntiGemDesign.radii.sheet),
            color = dsGroupedCardColor(),
            tonalElevation = AntiGemDesign.elevation.flat,
            modifier = Modifier
                .fillMaxWidth(0.92f)
                .wrapContentHeight()
                .padding(vertical = 16.dp)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(22.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Box(
                    modifier = Modifier
                        .size(54.dp)
                        .clip(CircleShape)
                        .background(
                            when (installerState) {
                                is LocalInstallerState.Success -> QuotaGreen.copy(alpha = 0.15f)
                                is LocalInstallerState.Error -> AppColors.danger.copy(alpha = 0.15f)
                                else -> AppColors.primary.copy(alpha = 0.15f)
                            }
                        ),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = when (installerState) {
                            is LocalInstallerState.Success -> Icons.Default.CheckCircle
                            is LocalInstallerState.Error -> Icons.Default.ErrorOutline
                            else -> DsRoundedIcons.Terminal
                        },
                        contentDescription = null,
                        tint = when (installerState) {
                            is LocalInstallerState.Success -> QuotaGreen
                            is LocalInstallerState.Error -> AppColors.danger
                            else -> AppColors.primary
                        },
                        modifier = Modifier.size(30.dp)
                    )
                }

                Spacer(modifier = Modifier.height(14.dp))

                Text(
                    text = when (installerState) {
                        is LocalInstallerState.Success -> stringResource(R.string.local_tools_install_dialog_local_tools_ready)
                        is LocalInstallerState.Error -> stringResource(R.string.local_tools_install_dialog_installation_error)
                        is LocalInstallerState.Idle -> stringResource(R.string.local_tools_install_dialog_install_local_linux_tools)
                        else -> stringResource(R.string.local_tools_install_dialog_setting_up_local_tools)
                    },
                    fontSize = 19.sp,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurface
                )

                Text(
                    text = when (installerState) {
                        is LocalInstallerState.Success -> stringResource(R.string.local_tools_install_dialog_termux_compatible_shell_coreutils_toolchain_are_now)
                        is LocalInstallerState.Error -> stringResource(R.string.local_tools_install_dialog_failed_to_configure_local_environment_you_can)
                        is LocalInstallerState.Idle -> stringResource(R.string.local_tools_install_dialog_select_how_you_would_like_to_download)
                        else -> stringResource(R.string.local_tools_install_dialog_downloading_and_unpacking_native_linux_toolchain_insid)
                    },
                    fontSize = 12.5.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 4.dp, bottom = 14.dp)
                )

                // Device Hardware Capabilities Card
                val hardwareInfo = remember { LocalEnvironmentManager.getDeviceHardwareInfo() }
                Surface(
                    shape = RoundedCornerShape(AntiGemDesign.radii.md),
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f)),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 14.dp)
                ) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                            Icon(DsRoundedIcons.Memory, null, modifier = Modifier.size(15.dp), tint = AppColors.primary)
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = stringResource(R.string.local_tools_install_dialog_device_hardware_capabilities),
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                        }

                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f))
                                    .padding(vertical = 5.dp, horizontal = 4.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                    Text(stringResource(R.string.local_tools_install_dialog_arch), fontSize = 9.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    Spacer(modifier = Modifier.height(1.dp))
                                    Text(hardwareInfo.arch, fontSize = 11.5.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace, color = AppColors.primary)
                                }
                            }
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(
                                        when (hardwareInfo.vaBits) {
                                            48 -> QuotaGreen.copy(alpha = 0.12f)
                                            39 -> AppColors.warning.copy(alpha = 0.12f)
                                            else -> MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f)
                                        }
                                    )
                                    .padding(vertical = 5.dp, horizontal = 4.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                    Text(stringResource(R.string.local_tools_install_dialog_address_space), fontSize = 9.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    Spacer(modifier = Modifier.height(1.dp))
                                    Text(
                                        when (hardwareInfo.vaBits) {
                                            48 -> stringResource(R.string.local_tools_install_dialog_48_bit)
                                            39 -> stringResource(R.string.local_tools_install_dialog_39_bit)
                                            else -> "N/A"
                                        },
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = when (hardwareInfo.vaBits) {
                                            48 -> QuotaGreen
                                            39 -> AppColors.warning
                                            else -> MaterialTheme.colorScheme.onSurfaceVariant
                                        }
                                    )
                                }
                            }
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(
                                        when (hardwareInfo.hasAtomics) {
                                            true -> QuotaGreen.copy(alpha = 0.12f)
                                            false -> AppColors.danger.copy(alpha = 0.12f)
                                            else -> MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f)
                                        }
                                    )
                                    .padding(vertical = 5.dp, horizontal = 4.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                    Text(stringResource(R.string.local_tools_install_dialog_atomics), fontSize = 9.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    Spacer(modifier = Modifier.height(1.dp))
                                    Text(
                                        when (hardwareInfo.hasAtomics) {
                                            true -> stringResource(R.string.local_tools_install_dialog_supported)
                                            false -> stringResource(R.string.claude_providers_page_none)
                                            else -> "N/A"
                                        },
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = when (hardwareInfo.hasAtomics) {
                                            true -> QuotaGreen
                                            false -> AppColors.danger
                                            else -> MaterialTheme.colorScheme.onSurfaceVariant
                                        }
                                    )
                                }
                            }
                        }
                    }
                }

                when (val state = installerState) {
                    is LocalInstallerState.Idle -> {
                        Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            // Option 1: Auto Download
                            Surface(
                                shape = RoundedCornerShape(AntiGemDesign.radii.md),
                                color = if (selectedSourceType == 0) dsSoftSelectedFill() else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
                                border = BorderStroke(1.dp, if (selectedSourceType == 0) MaterialTheme.colorScheme.onSurface.copy(alpha = 0.35f) else MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)),
                                modifier = Modifier.fillMaxWidth().clickable { selectedSourceType = 0 }
                            ) {
                                Row(modifier = Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                                    DsRadioButton(selected = selectedSourceType == 0, onClick = { selectedSourceType = 0 })
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Column(modifier = Modifier.weight(1f)) {
                                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                            Text(stringResource(R.string.local_tools_install_dialog_auto_download_github), fontSize = 13.5.sp, fontWeight = FontWeight.Bold)
                                            DsStatusPill(stringResource(R.string.explorer_dialogs_recommended), DsStatusTone.SUCCESS)
                                        }
                                        Text(
                                            text = stringResource(R.string.local_tools_install_dialog_auto_downloads_verified_antigem_rootfs_350mb_with, LocalEnvironmentManager.ROOTFS_SIZE_LABEL),
                                            fontSize = 11.5.sp,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                }
                            }

                            // Ubuntu chroot
                            Surface(
                                shape = RoundedCornerShape(AntiGemDesign.radii.md),
                                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
                                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)),
                                modifier = Modifier.fillMaxWidth().clickable { showChrootSetup = true }
                            ) {
                                Row(modifier = Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                                    Icon(Icons.Outlined.Storage, null, tint = AppColors.primary, modifier = Modifier.padding(horizontal = 12.dp).size(20.dp))
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text("Ubuntu chroot（root）", fontSize = 13.5.sp, fontWeight = FontWeight.Bold)
                                        Text("给已 root 手机（Magisk / KernelSU / APatch）用的真正 Ubuntu：会打开它自己的设置页", fontSize = 11.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                    Icon(DsRoundedIcons.Right, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }

                            // Option 2: Local ZIP File
                            Surface(
                                shape = RoundedCornerShape(AntiGemDesign.radii.md),
                                color = if (selectedSourceType == 2) dsSoftSelectedFill() else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
                                border = BorderStroke(1.dp, if (selectedSourceType == 2) MaterialTheme.colorScheme.onSurface.copy(alpha = 0.35f) else MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)),
                                modifier = Modifier.fillMaxWidth().clickable { selectedSourceType = 2 }
                            ) {
                                Column(modifier = Modifier.padding(12.dp)) {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        DsRadioButton(selected = selectedSourceType == 2, onClick = { selectedSourceType = 2 })
                                        Spacer(modifier = Modifier.width(6.dp))
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(stringResource(R.string.local_tools_install_dialog_local_zip_archive), fontSize = 13.5.sp, fontWeight = FontWeight.Bold)
                                            Text(stringResource(R.string.local_tools_install_dialog_pick_an_existing_bootstrap_zip_file_from), fontSize = 11.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                        }
                                    }
                                    if (selectedSourceType == 2) {
                                        Spacer(modifier = Modifier.height(8.dp))
                                        DsButton(
                                            text = if (selectedFileUri != null) stringResource(R.string.local_tools_install_dialog_change_selected_zip) else stringResource(R.string.local_tools_install_dialog_browse_select_zip_file),
                                            kind = DsButtonKind.OUTLINE,
                                            leadingIcon = DsRoundedIcons.FolderOpen,
                                            modifier = Modifier.fillMaxWidth(),
                                            minHeight = 38.dp,
                                            onClick = { zipPickerLauncher.launch("*/*") }
                                        )
                                        if (selectedFileUri != null) {
                                            Text(
                                                text = stringResource(R.string.local_tools_install_dialog_selected, (selectedFileUri.toString().substringAfterLast("/")).toString()),
                                                fontSize = 10.5.sp,
                                                fontFamily = FontFamily.Monospace,
                                                color = QuotaGreen,
                                                modifier = Modifier.padding(top = 4.dp)
                                            )
                                        }
                                        if (hasExistingEnv) {
                                            Row(
                                                verticalAlignment = Alignment.CenterVertically,
                                                modifier = Modifier.fillMaxWidth().padding(top = 6.dp).clickable { overwriteHomeFromZip = !overwriteHomeFromZip }
                                            ) {
                                                DsCheckbox(checked = overwriteHomeFromZip, onCheckedChange = { overwriteHomeFromZip = it })
                                                Text(
                                                    text = "完整恢复备份（覆盖 home/；默认仅修复系统并保留项目与登录状态）",
                                                    fontSize = 11.5.sp,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                                )
                                            }
                                        }
                                    }
                                }
                            }

                            // Option 3: Base Minimum Termux
                            Surface(
                                shape = RoundedCornerShape(AntiGemDesign.radii.md),
                                color = if (selectedSourceType == 1) dsSoftSelectedFill() else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
                                border = BorderStroke(1.dp, if (selectedSourceType == 1) MaterialTheme.colorScheme.onSurface.copy(alpha = 0.35f) else MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)),
                                modifier = Modifier.fillMaxWidth().clickable { selectedSourceType = 1 }
                            ) {
                                Row(modifier = Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                                    DsRadioButton(selected = selectedSourceType == 1, onClick = { selectedSourceType = 1 })
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Column(modifier = Modifier.weight(1f)) {
                                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                            Text(stringResource(R.string.local_tools_install_dialog_base_minimum_termux), fontSize = 13.5.sp, fontWeight = FontWeight.Bold)
                                            DsStatusPill(stringResource(R.string.local_tools_install_dialog_minimal_33mb), DsStatusTone.NEUTRAL)
                                        }
                                        Text(
                                            text = stringResource(R.string.local_tools_install_dialog_downloads_clean_official_termux_base_bootstrap_with, (LocalEnvironmentManager.getBootstrapArch()).toString()),
                                            fontSize = 11.5.sp,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                }
                            }
                        }
                    }

                    is LocalInstallerState.Discovering -> {
                        DsLoadingRow(state.message, modifier = Modifier.padding(vertical = 12.dp))
                    }

                    is LocalInstallerState.AwaitingConfirmation -> {
                        val info = state.packageInfo
                        Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Text(stringResource(R.string.local_tools_install_dialog_found_termux_bootstrap_package), fontSize = 13.5.sp, fontWeight = FontWeight.Bold)
                            Surface(
                                shape = RoundedCornerShape(AntiGemDesign.radii.md),
                                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f)),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                        Text(stringResource(R.string.local_tools_install_dialog_release_tag), fontSize = 11.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                        Text(info.releaseTag, fontSize = 11.5.sp, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.SemiBold)
                                    }
                                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                        Text(stringResource(R.string.local_tools_install_dialog_architecture), fontSize = 11.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                        Text(info.arch, fontSize = 11.5.sp, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold, color = AppColors.primary)
                                    }
                                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                        Text(stringResource(R.string.local_tools_install_dialog_package_size), fontSize = 11.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                        Text(info.sizeFormatted, fontSize = 11.5.sp, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold, color = QuotaGreen)
                                    }
                                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                        Text(stringResource(R.string.local_tools_install_dialog_target_sandbox), fontSize = 11.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                        Text(info.packageName, fontSize = 11.5.sp, fontFamily = FontFamily.Monospace)
                                    }
                                    DsHairlineDivider(Modifier.padding(vertical = 4.dp))
                                    Text(text = info.url, fontSize = 10.5.sp, fontFamily = FontFamily.Monospace, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2)
                                }
                            }
                        }
                    }

                    is LocalInstallerState.Downloading -> {
                        val downloadedStr = LocalEnvironmentManager.formatFileSize(state.bytesDownloaded)
                        val totalStr = LocalEnvironmentManager.formatFileSize(state.totalBytes)
                        val pct = (state.progressFraction * 100).toInt()
                        val animatedProgress by animateFloatAsState(state.progressFraction, tween(300, easing = LinearEasing), label = "progress")
                        Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            DsProgress(
                                progress = animatedProgress,
                                label = "${stringResource(R.string.local_tools_install_dialog_step_1_downloading_importing)} · $pct%"
                            )
                            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                Text("$downloadedStr / $totalStr", fontSize = 11.5.sp, fontFamily = FontFamily.Monospace, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                Text(state.speedText, fontSize = 11.5.sp, fontFamily = FontFamily.Monospace, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }

                    is LocalInstallerState.Extracting -> {
                        val pct = (state.progressFraction * 100).toInt()
                        val animatedProgress by animateFloatAsState(state.progressFraction, tween(200, easing = LinearEasing), label = "extract_progress")
                        Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            DsProgress(
                                progress = animatedProgress,
                                label = "${stringResource(R.string.local_tools_install_dialog_step_2_unzipping_extracting)} · $pct%"
                            )
                            Text(state.currentFileName, fontSize = 11.sp, fontFamily = FontFamily.Monospace, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                        }
                    }

                    is LocalInstallerState.Configuring -> {
                        Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            DsProgress(
                                progress = state.progressFraction,
                                label = stringResource(R.string.local_tools_install_dialog_step_3_configuring_shell_permissions)
                            )
                            Text(state.stepDescription, fontSize = 11.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }

                    is LocalInstallerState.Verifying -> {
                        DsLoadingRow(stringResource(R.string.local_tools_install_dialog_step_4_verifying_local_environment))
                    }

                    is LocalInstallerState.Success -> {
                        DsHintBanner(
                            text = "${state.message}\n${stringResource(R.string.local_tools_install_dialog_installed_at, state.prefixPath.toString())}\n${stringResource(R.string.local_tools_install_dialog_disk_space, state.totalDiskUsageFormatted.toString())}",
                            icon = Icons.Outlined.CheckCircle,
                            tone = DsStatusTone.SUCCESS
                        )
                    }

                    is LocalInstallerState.Error -> {
                        DsHintBanner(
                            text = state.errorMessage,
                            icon = Icons.Outlined.ErrorOutline,
                            tone = DsStatusTone.DANGER
                        )
                    }
                }

                // LIVE INSTALLATION LOG CONSOLE
                val installerLogs by LocalEnvironmentManager.installerLogs.collectAsState()
                var showLogs by remember { mutableStateOf(true) }
                val logsListState = rememberLazyListState()

                LaunchedEffect(installerLogs.size) {
                    if (installerLogs.isNotEmpty()) {
                        logsListState.animateScrollToItem(installerLogs.size - 1)
                    }
                }

                if (installerState !is LocalInstallerState.Idle) {
                    Spacer(modifier = Modifier.height(14.dp))
                    Column(modifier = Modifier.fillMaxWidth()) {
                        DsDisclosureHeader(
                            title = stringResource(R.string.local_tools_install_dialog_installation_logs, installerLogs.size.toString()),
                            expanded = showLogs,
                            onToggle = { showLogs = !showLogs },
                            compact = true
                        )
                        DsExpandableContent(expanded = showLogs) {
                            LazyColumn(
                                state = logsListState,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 60.dp, max = 150.dp)
                                    .clip(RoundedCornerShape(AntiGemDesign.radii.sm))
                                    .background(AppColors.terminalBg)
                                    .padding(8.dp)
                            ) {
                                if (installerLogs.isEmpty()) {
                                    item {
                                        Text(
                                            text = stringResource(R.string.local_tools_install_dialog_logs_will_appear_here_once_installation_begins),
                                            fontSize = 10.sp,
                                            fontFamily = FontFamily.Monospace,
                                            color = Color.Gray
                                        )
                                    }
                                } else {
                                    items(installerLogs) { logLine ->
                                        Text(
                                            text = logLine,
                                            fontSize = 10.sp,
                                            fontFamily = FontFamily.Monospace,
                                            lineHeight = 13.sp,
                                            color = if (logLine.contains("⚠") || logLine.contains("Fail") || logLine.contains("Error")) {
                                                AppColors.danger
                                            } else if (logLine.contains("✓") || logLine.contains("Success") || logLine.contains("ready") || logLine.contains("Extracted")) {
                                                QuotaGreen
                                            } else {
                                                AppColors.editorText
                                            }
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                Spacer(modifier = Modifier.height(18.dp))

                // Bottom Buttons
                when (val state = installerState) {
                    is LocalInstallerState.Idle -> {
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            DsButton(
                                text = when (selectedSourceType) {
                                    0 -> stringResource(R.string.local_tools_install_dialog_download_install_antigem_350mb)
                                    1 -> stringResource(R.string.local_tools_install_dialog_download_base_termux_33mb)
                                    else -> if (selectedFileUri != null) stringResource(R.string.local_tools_install_dialog_install_local_zip) else stringResource(R.string.local_tools_install_dialog_choose_zip)
                                },
                                leadingIcon = DsRoundedIcons.Download,
                                modifier = Modifier.weight(1f),
                                onClick = {
                                    when (selectedSourceType) {
                                        0 -> LocalEnvironmentManager.launchInstall(context, authPreferences, BootstrapSource.Auto)
                                        1 -> LocalEnvironmentManager.launchInstall(context, authPreferences, BootstrapSource.BaseMinimum)
                                        2 -> {
                                            if (selectedFileUri != null) {
                                                val source = BootstrapSource.LocalZipUri(selectedFileUri!!)
                                                val mode = if (hasExistingEnv && overwriteHomeFromZip) InstallMode.RESTORE_FULL_BACKUP else null
                                                LocalEnvironmentManager.launchInstall(context, authPreferences, source, mode)
                                            } else {
                                                zipPickerLauncher.launch("*/*")
                                            }
                                        }
                                    }
                                }
                            )
                            DsButton(
                                text = stringResource(R.string.accounts_ui_cancel),
                                kind = DsButtonKind.OUTLINE,
                                onClick = onDismiss
                            )
                        }
                    }

                    is LocalInstallerState.AwaitingConfirmation -> {
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            DsButton(
                                text = stringResource(R.string.local_tools_install_dialog_confirm_download),
                                leadingIcon = DsRoundedIcons.Download,
                                modifier = Modifier.weight(1f),
                                onClick = {
                                    LocalEnvironmentManager.launchInstall(context, authPreferences, BootstrapSource.DirectUrl(state.packageInfo.url))
                                }
                            )
                            DsButton(
                                text = stringResource(R.string.android_dev_screen_change),
                                kind = DsButtonKind.OUTLINE,
                                onClick = { LocalEnvironmentManager.resetState() }
                            )
                        }
                    }

                    is LocalInstallerState.Discovering -> {
                        DsButton(
                            text = stringResource(R.string.local_tools_install_dialog_cancel_search),
                            kind = DsButtonKind.OUTLINE,
                            modifier = Modifier.fillMaxWidth(),
                            onClick = { LocalEnvironmentManager.resetState() }
                        )
                    }

                    is LocalInstallerState.Success -> {
                        DsButton(
                            text = stringResource(R.string.browser_screen_done),
                            leadingIcon = DsRoundedIcons.Check,
                            modifier = Modifier.fillMaxWidth(),
                            onClick = onDismiss
                        )
                    }

                    is LocalInstallerState.Error -> {
                        Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                DsButton(
                                    text = stringResource(R.string.chat_screen_retry),
                                    leadingIcon = DsRoundedIcons.Refresh,
                                    modifier = Modifier.weight(1f),
                                    onClick = {
                                        when (selectedSourceType) {
                                            0 -> LocalEnvironmentManager.launchInstall(context, authPreferences, BootstrapSource.Auto)
                                            1 -> LocalEnvironmentManager.launchInstall(context, authPreferences, BootstrapSource.BaseMinimum)
                                            2 -> {
                                                val source = selectedFileUri?.let { BootstrapSource.LocalZipUri(it) } ?: BootstrapSource.Auto
                                                val mode = if (selectedFileUri != null && hasExistingEnv && overwriteHomeFromZip) InstallMode.RESTORE_FULL_BACKUP else null
                                                LocalEnvironmentManager.launchInstall(context, authPreferences, source, mode)
                                            }
                                        }
                                    }
                                )
                                DsButton(
                                    text = stringResource(R.string.local_tools_install_dialog_change_source),
                                    kind = DsButtonKind.OUTLINE,
                                    modifier = Modifier.weight(1f),
                                    onClick = { LocalEnvironmentManager.resetState() }
                                )
                            }
                            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                DsButton(
                                    text = stringResource(R.string.browser_screen_clear_all_2),
                                    kind = DsButtonKind.DANGER,
                                    leadingIcon = DsRoundedIcons.Delete,
                                    modifier = Modifier.weight(1f),
                                    onClick = {
                                        LocalEnvironmentManager.launchReset(context) {
                                            scope.launch { authPreferences.setLocalToolsInstalled(false) }
                                        }
                                        onDismiss()
                                    }
                                )
                                DsButton(
                                    text = stringResource(R.string.accounts_ui_close),
                                    kind = DsButtonKind.OUTLINE,
                                    onClick = onDismiss
                                )
                            }
                        }
                    }

                    else -> {
                        DsButton(
                            text = stringResource(R.string.local_tools_install_dialog_run_in_background),
                            kind = DsButtonKind.OUTLINE,
                            modifier = Modifier.fillMaxWidth(),
                            onClick = onDismiss
                        )
                    }
                }
            }
        }
    }
}
