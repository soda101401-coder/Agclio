package ai.antigem.ui.updater

import ai.antigem.ui.components.ExternalWebLinkResult
import ai.antigem.ui.components.openExternalWebLink
import ai.antigem.ui.designsystem.DsStatusPill
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsBottomSheet
import ai.antigem.ui.designsystem.dsSheetContainerColor
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsProgress
import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsStatusTone

import ai.antigem.core.resources.R
import android.text.format.Formatter
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ai.antigem.data.updater.AppUpdateInfo
import ai.antigem.data.updater.AppUpdateManager
import ai.antigem.data.updater.DownloadState
import ai.antigem.theme.AppColors
import kotlinx.coroutines.launch
import java.io.File
import ai.antigem.ui.designsystem.DsExpandableContent
import ai.antigem.ui.designsystem.DsMorphingContent

internal const val AGCLIO_PROJECT_URL = "https://github.com/soda101401-coder/Agclio"

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AppUpdateDialog(
    updateInfo: AppUpdateInfo,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val coroutineScope = rememberCoroutineScope()
    val updateManager = remember { AppUpdateManager(context) }

    var downloadState by remember { mutableStateOf<DownloadState>(DownloadState.Idle) }
    var installRequest by remember { mutableStateOf<AppUpdateManager.ApkInstallRequest?>(null) }

    var githubOpenFailed by remember { mutableStateOf(false) }
    val unknownDownloadError = stringResource(R.string.main_ui_unknown_error)

    val primaryColor = DsRoundedIcons.foreground()
    val sheetColor = dsSheetContainerColor()
    val onSurfaceColor = MaterialTheme.colorScheme.onSurface
    val onSurfaceVariantColor = MaterialTheme.colorScheme.onSurfaceVariant
    val surfaceVariantColor = MaterialTheme.colorScheme.surfaceVariant

    val updateLabel = when (downloadState) {
        is DownloadState.Downloading -> stringResource(R.string.app_update_dialog_downloading)
        is DownloadState.Completed -> stringResource(R.string.app_update_dialog_install)
        is DownloadState.Error -> stringResource(R.string.chat_screen_retry)
        else -> stringResource(R.string.claude_settings_screen_update)
    }
    val downloading = downloadState is DownloadState.Downloading
    val runUpdate: () -> Unit = {
        if (downloadState is DownloadState.Completed) {
            val file = (downloadState as DownloadState.Completed).file
            installRequest = updateManager.requestApkInstall(file)
        } else if (downloadState !is DownloadState.Downloading) {
            coroutineScope.launch {
                downloadState = DownloadState.Downloading(0f, 0L, 0L)
                val result = updateManager.downloadApk(updateInfo.downloadUrl) { progress, down, total ->
                    downloadState = DownloadState.Downloading(progress, down, total)
                }
                result.onSuccess { apkFile ->
                    downloadState = DownloadState.Completed(apkFile)
                    installRequest = updateManager.requestApkInstall(apkFile)
                }.onFailure { err ->
                    downloadState = DownloadState.Error(err.localizedMessage?.takeIf(String::isNotBlank) ?: unknownDownloadError)
                }
            }
        }
    }

    DsBottomSheet(
        onDismiss = {
            if (!updateInfo.isCritical && downloadState !is DownloadState.Downloading) {
                onDismiss()
            }
        },
        skipPartiallyExpanded = true,
        dismissible = !(updateInfo.isCritical || downloadState is DownloadState.Downloading),
        containerColor = sheetColor
    ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(AgclioDesign.spacing.xl)
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f, fill = false)
                        .verticalScroll(rememberScrollState())
                ) {
                // Header with themed icon
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Icon(
                        imageVector = DsRoundedIcons.Download,
                        contentDescription = null,
                        tint = DsRoundedIcons.foreground(),
                        modifier = Modifier.size(DsRoundedIcons.popoverSize)
                    )
                    Spacer(modifier = Modifier.width(AgclioDesign.spacing.md))

                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.app_update_dialog_new_update_available),
                            color = onSurfaceColor,
                            style = MaterialTheme.typography.titleLarge
                        )
                        Text(
                            text = if (updateInfo.isCritical) stringResource(R.string.app_update_dialog_critical_release) else stringResource(R.string.app_update_dialog_release_update),
                            color = if (updateInfo.isCritical) AppColors.danger else primaryColor,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium
                        )
                    }
                }

                Spacer(modifier = Modifier.height(14.dp))

                // Version & Package Badge Row
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(AgclioDesign.radii.md))
                        .background(surfaceVariantColor.copy(alpha = 0.5f))
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(
                        modifier = Modifier.weight(1f),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "v${updateInfo.currentVersionName}",
                            color = onSurfaceVariantColor,
                            fontSize = 12.5.sp,
                            fontFamily = FontFamily.Monospace,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Icon(
                            imageVector = DsRoundedIcons.Forward,
                            contentDescription = null,
                            tint = primaryColor,
                            modifier = Modifier
                                .padding(horizontal = 6.dp)
                                .size(13.dp)
                        )
                        Text(
                            text = "v${updateInfo.versionName}",
                            color = primaryColor,
                            fontSize = 12.5.sp,
                            fontWeight = FontWeight.Bold,
                            fontFamily = FontFamily.Monospace,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false)
                        )
                    }

                    DsStatusPill(label = updateInfo.packageName)
                }

                Spacer(modifier = Modifier.height(12.dp))

                // Changelog Card
                Text(
                    text = stringResource(R.string.app_update_dialog_what_s_new),
                    color = onSurfaceVariantColor,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 0.8.sp
                )

                Spacer(modifier = Modifier.height(6.dp))

                // Compose has no scrollbar of its own: when the list is longer than the card, draw a thumb on the right and
                // fade out the bottom edge while there is more below, so it's clear the changelog scrolls
                val changelogScroll = rememberScrollState()
                val changelogBg = surfaceVariantColor.copy(alpha = 0.35f)
                val changelogFade = changelogBg.compositeOver(sheetColor)
                val thumbColor = onSurfaceColor.copy(alpha = 0.35f)
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 160.dp)
                        .clip(RoundedCornerShape(AgclioDesign.radii.md))
                        .background(changelogBg)
                        .drawWithContent {
                            drawContent()
                            val max = changelogScroll.maxValue
                            if (max <= 0 || max == Int.MAX_VALUE) return@drawWithContent
                            val inset = 10.dp.toPx()
                            if (changelogScroll.canScrollForward) {
                                val fadeH = 28.dp.toPx()
                                drawRect(
                                    brush = Brush.verticalGradient(
                                        colors = listOf(changelogFade.copy(alpha = 0f), changelogFade),
                                        startY = size.height - fadeH,
                                        endY = size.height
                                    ),
                                    topLeft = Offset(0f, size.height - fadeH),
                                    size = Size(size.width, fadeH)
                                )
                            }
                            val viewport = size.height - 2 * inset
                            val track = size.height - 2 * 6.dp.toPx()
                            val thumbH = (track * viewport / (viewport + max)).coerceAtLeast(18.dp.toPx())
                            val thumbY = 6.dp.toPx() + (track - thumbH) * changelogScroll.value / max
                            val thumbW = 3.dp.toPx()
                            drawRoundRect(
                                color = thumbColor,
                                topLeft = Offset(size.width - thumbW - 4.dp.toPx(), thumbY),
                                size = Size(thumbW, thumbH),
                                cornerRadius = CornerRadius(thumbW / 2)
                            )
                        }
                        .padding(10.dp)
                ) {
                    // One numbered row per version.json changelog entry
                    val changelogItems = updateInfo.changelog
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .verticalScroll(changelogScroll)
                            .padding(end = if (changelogScroll.maxValue > 0) 8.dp else 0.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        changelogItems.forEachIndexed { index, item ->
                            Row(modifier = Modifier.fillMaxWidth()) {
                                Text(
                                    text = "${index + 1}.",
                                    color = primaryColor,
                                    fontSize = 12.5.sp,
                                    lineHeight = 17.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    modifier = Modifier.widthIn(min = 20.dp)
                                )
                                Text(
                                    text = item,
                                    color = onSurfaceColor,
                                    fontSize = 12.5.sp,
                                    lineHeight = 17.sp,
                                    modifier = Modifier.weight(1f)
                                )
                            }
                        }
                    }
                }

                Spacer(modifier = Modifier.height(14.dp))

                // Download Progress & States
                DsMorphingContent(
                    targetState = downloadState,
                    modifier = Modifier.fillMaxWidth(),
                    contentKey = { it::class },
                    label = "app_update_download_state"
                ) { state ->
                    Column(Modifier.fillMaxWidth()) {
                        when (state) {
                            is DownloadState.Downloading -> {
                                Column(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs)
                                ) {
                                    if (state.totalBytes > 0L) {
                                        val progress = state.progress.coerceIn(0f, 1f)
                                        DsProgress(
                                            progress = progress,
                                            label = stringResource(R.string.app_update_dialog_downloading),
                                            showPercent = true
                                        )
                                        Text(
                                            text = "${Formatter.formatFileSize(context, state.downloadedBytes)} / " +
                                                Formatter.formatFileSize(context, state.totalBytes),
                                            style = AgclioDesign.typography.rowSubtitle,
                                            color = onSurfaceVariantColor,
                                            modifier = Modifier.align(Alignment.End)
                                        )
                                    } else {
                                        DsLoadingRow(label = stringResource(R.string.app_update_dialog_downloading))
                                        if (state.downloadedBytes > 0L) Text(
                                            text = stringResource(
                                                R.string.component_transfer_received,
                                                Formatter.formatFileSize(context, state.downloadedBytes)
                                            ),
                                            style = AgclioDesign.typography.rowSubtitle,
                                            color = onSurfaceVariantColor
                                        )
                                    }
                                }
                                Spacer(Modifier.height(AgclioDesign.spacing.md))
                            }
                            is DownloadState.Completed -> {
                                DsHintBanner(
                                    text = stringResource(when (installRequest) {
                                        AppUpdateManager.ApkInstallRequest.LAUNCHED -> R.string.app_update_dialog_installer_opened
                                        AppUpdateManager.ApkInstallRequest.PERMISSION_REQUIRED -> R.string.app_update_dialog_install_permission
                                        AppUpdateManager.ApkInstallRequest.FAILED -> R.string.app_update_dialog_installer_failed
                                        null -> R.string.app_update_dialog_ready_to_install
                                    }),
                                    tone = when (installRequest) {
                                        AppUpdateManager.ApkInstallRequest.PERMISSION_REQUIRED -> DsStatusTone.WARNING
                                        AppUpdateManager.ApkInstallRequest.FAILED -> DsStatusTone.DANGER
                                        else -> DsStatusTone.SUCCESS
                                    }
                                )
                                Spacer(Modifier.height(AgclioDesign.spacing.md))
                            }
                            is DownloadState.Error -> {
                                DsHintBanner(
                                    text = stringResource(R.string.app_update_dialog_download_failed, state.message.toString()),
                                    tone = DsStatusTone.DANGER
                                )
                                Spacer(Modifier.height(AgclioDesign.spacing.md))
                            }
                            else -> {}
                        }
                    }
                }

                DsButton(
                    text = "GitHub",
                    onClick = {
                        githubOpenFailed = openExternalWebLink(context, AGCLIO_PROJECT_URL) !=
                            ExternalWebLinkResult.OPENED
                    },
                    modifier = Modifier.fillMaxWidth(),
                    kind = DsButtonKind.TEXT,
                    leadingIcon = DsRoundedIcons.External
                )
                Spacer(Modifier.height(AgclioDesign.spacing.sm))
                DsExpandableContent(expanded = githubOpenFailed) {
                    DsHintBanner(
                        text = stringResource(R.string.app_update_dialog_open_github_failed),
                        tone = DsStatusTone.WARNING
                    )
                    Spacer(Modifier.height(AgclioDesign.spacing.sm))
                }
                }
                Spacer(Modifier.height(AgclioDesign.spacing.sm))
                DsButton(
                    text = updateLabel,
                    onClick = runUpdate,
                    modifier = Modifier.fillMaxWidth(),
                    enabled = !downloading,
                    loading = downloading
                )
            }
    }
}
