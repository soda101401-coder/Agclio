package com.agclio.ui.video

import com.agclio.core.resources.R
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.agclio.core.video.VideoBridgeClient
import com.agclio.core.video.VideoDraftCloudSync
import com.agclio.theme.AgclioDesign
import com.agclio.ui.designsystem.DsBottomSheet
import com.agclio.ui.designsystem.DsButton
import com.agclio.ui.designsystem.DsButtonKind
import com.agclio.ui.designsystem.DsButtonSize
import com.agclio.ui.designsystem.DsConfirmDialog
import com.agclio.ui.designsystem.DsGroupedListRow
import com.agclio.ui.designsystem.DsHairlineDivider
import com.agclio.ui.designsystem.dsSheetCardColor
import com.agclio.ui.designsystem.DsSnapBottomSheet
import com.agclio.ui.designsystem.DsSheetActionRow
import com.agclio.ui.designsystem.DsSheetCardGroup
import com.agclio.ui.designsystem.DsIconButton
import com.agclio.ui.designsystem.DsInputDialog
import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.ui.designsystem.DsMorphSwapStyle
import com.agclio.ui.designsystem.DsSegmentOption
import com.agclio.ui.designsystem.DsSegmentedContent
import com.agclio.ui.designsystem.DsSettingsRow
import com.agclio.ui.designsystem.DsSlidingSelector
import com.agclio.ui.designsystem.DsSlidingSelectorSize
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private enum class DraftsSheetTab { LOCAL, CLOUD }

/**
 * Full draft box bottom sheet: manages local drafts (switch, rename, delete, upload to cloud)
 * and zero-server cloud drafts synced via Agclio's configured S3/R2 or WebDAV storage.
 */
@Composable
internal fun VideoDraftsSheet(
    sessions: List<VideoBridgeClient.SessionSummary>,
    activePlanId: String?,
    isBusy: Boolean,
    cloudTarget: VideoDraftCloudSync.RemoteTargetInfo? = null,
    remoteDrafts: List<VideoDraftCloudSync.RemoteDraftItem> = emptyList(),
    isCloudSyncing: Boolean = false,
    cloudSyncStatus: String? = null,
    onOpenSession: (VideoBridgeClient.SessionSummary) -> Unit,
    onRenameSession: (planId: String, newTitle: String) -> Unit,
    onDeleteSession: (planId: String) -> Unit,
    onRefreshCloud: () -> Unit = {},
    onUploadToCloud: (planId: String, includePrimaryVideo: Boolean, passphrase: CharArray) -> Unit = { _, _, pass -> pass.fill('\u0000') },
    onRestoreFromCloud: (remoteItem: VideoDraftCloudSync.RemoteDraftItem, passphrase: CharArray) -> Unit = { _, pass -> pass.fill('\u0000') },
    onDeleteRemote: (remoteItem: VideoDraftCloudSync.RemoteDraftItem) -> Unit = {},
    onDismiss: () -> Unit,
) {
    var activeTab by remember { mutableStateOf(DraftsSheetTab.LOCAL) }
    var renamingTarget by remember { mutableStateOf<VideoBridgeClient.SessionSummary?>(null) }
    var deletingTarget by remember { mutableStateOf<VideoBridgeClient.SessionSummary?>(null) }
    var uploadingTarget by remember { mutableStateOf<VideoBridgeClient.SessionSummary?>(null) }
    var pendingEncryptedUpload by remember { mutableStateOf<Pair<VideoBridgeClient.SessionSummary, Boolean>?>(null) }
    var pendingEncryptedRestore by remember { mutableStateOf<VideoDraftCloudSync.RemoteDraftItem?>(null) }
    var deletingRemoteTarget by remember { mutableStateOf<VideoDraftCloudSync.RemoteDraftItem?>(null) }

    LaunchedEffect(activeTab, cloudTarget) {
        if (activeTab == DraftsSheetTab.CLOUD && cloudTarget != null && remoteDrafts.isEmpty() && !isCloudSyncing) {
            onRefreshCloud()
        }
    }

    val subtitleText = if (activeTab == DraftsSheetTab.LOCAL) {
        stringResource(R.string.video_drafts_local_count, sessions.size)
    } else if (cloudTarget != null) {
        "${cloudTarget.providerLabel} · ${cloudTarget.locationLabel}"
    } else {
        stringResource(R.string.video_drafts_cloud_not_configured)
    }

    DsBottomSheet(
        onDismiss = onDismiss,
        title = stringResource(R.string.video_studio_drafts),
        subtitle = subtitleText,
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
        ) {
            DsSlidingSelector(
                options = listOf(
                    DsSegmentOption(DraftsSheetTab.LOCAL, stringResource(R.string.video_drafts_tab_local)),
                    DsSegmentOption(DraftsSheetTab.CLOUD, stringResource(R.string.video_drafts_tab_cloud)),
                ),
                selected = activeTab,
                onSelect = { activeTab = it },
                size = DsSlidingSelectorSize.Compact,
                modifier = Modifier.fillMaxWidth(),
            )

            if (!cloudSyncStatus.isNullOrBlank()) {
                Text(
                    text = cloudSyncStatus,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            DsSegmentedContent(
                selected = activeTab,
                indexOf = { it.ordinal },
                style = DsMorphSwapStyle.SCALE_MORPH,
                modifier = Modifier.fillMaxWidth(),
                label = "video_drafts_sheet_tab",
            ) { tab ->
                if (tab == DraftsSheetTab.LOCAL) {
                    LocalDraftsList(
                        sessions = sessions,
                        activePlanId = activePlanId,
                        isBusy = isBusy || isCloudSyncing,
                        onOpenSession = {
                            onOpenSession(it)
                            onDismiss()
                        },
                        onUploadClick = { uploadingTarget = it },
                        onRenameClick = { renamingTarget = it },
                        onDeleteClick = { deletingTarget = it },
                    )
                } else {
                    CloudDraftsList(
                        cloudTarget = cloudTarget,
                        remoteDrafts = remoteDrafts,
                        isCloudSyncing = isCloudSyncing,
                        onRestore = { item ->
                            if (item.encrypted) pendingEncryptedRestore = item
                            else onRestoreFromCloud(item, charArrayOf())
                        },
                        onDelete = { deletingRemoteTarget = it },
                    )
                }
            }
        }
    }

    renamingTarget?.let { target ->
        DsInputDialog(
            title = stringResource(R.string.video_drafts_rename_title),
            initialValue = target.title?.takeIf { it.isNotBlank() } ?: target.fileName,
            confirmLabel = stringResource(R.string.video_drafts_save),
            dismissLabel = stringResource(R.string.video_drafts_cancel),
            placeholder = stringResource(R.string.video_drafts_rename_placeholder),
            maxLength = 80,
            onConfirm = { newTitle ->
                onRenameSession(target.planId, newTitle)
                renamingTarget = null
            },
            onDismiss = { renamingTarget = null },
        )
    }

    deletingTarget?.let { target ->
        DsConfirmDialog(
            title = stringResource(R.string.video_drafts_delete_title),
            message = stringResource(R.string.video_drafts_delete_message, target.displayTitle),
            confirmLabel = stringResource(R.string.video_bgm_delete),
            dismissLabel = stringResource(R.string.video_drafts_cancel),
            destructive = true,
            onConfirm = {
                onDeleteSession(target.planId)
                deletingTarget = null
            },
            onDismiss = { deletingTarget = null },
        )
    }

    uploadingTarget?.let { target ->
        DsSnapBottomSheet(
            onDismiss = { uploadingTarget = null },
        ) { _ ->
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = AgclioDesign.spacing.lg, vertical = AgclioDesign.spacing.md),
                verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md),
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xxs)) {
                    Text(
                        text = stringResource(R.string.video_drafts_sync_to_cloud_title),
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        text = target.displayTitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Text(
                    text = stringResource(R.string.video_drafts_sync_mode_desc),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                DsSheetCardGroup(count = 2) { index ->
                    when (index) {
                        0 -> DsSheetActionRow(
                            title = stringResource(R.string.video_drafts_upload_light_title),
                            subtitle = stringResource(R.string.video_drafts_upload_light_subtitle),
                            icon = DsRoundedIcons.Cloud,
                            onClick = {
                                pendingEncryptedUpload = target to false
                                uploadingTarget = null
                            },
                        )
                        else -> DsSheetActionRow(
                            title = stringResource(R.string.video_drafts_upload_full_title),
                            subtitle = stringResource(R.string.video_drafts_upload_full_subtitle),
                            icon = DsRoundedIcons.Upload,
                            onClick = {
                                pendingEncryptedUpload = target to true
                                uploadingTarget = null
                            },
                        )
                    }
                }
            }
        }
    }

    pendingEncryptedUpload?.let { (target, full) ->
        val passTooShortMsg = stringResource(R.string.video_drafts_passphrase_too_short)
        DsInputDialog(
            title = stringResource(R.string.video_drafts_encrypt_title),
            label = stringResource(R.string.video_drafts_passphrase_min_label),
            supportingText = stringResource(R.string.video_drafts_encrypt_hint),
            initialValue = "",
            secret = true,
            showPasswordDescription = stringResource(R.string.video_drafts_show_passphrase),
            hidePasswordDescription = stringResource(R.string.video_drafts_hide_passphrase),
            confirmLabel = stringResource(R.string.video_drafts_encrypt_upload),
            dismissLabel = stringResource(R.string.video_drafts_cancel),
            onDismiss = { pendingEncryptedUpload = null },
            onConfirm = { value ->
                val pass = value.trim()
                if (pass.length < 8) {
                    com.agclio.ui.components.AppToastHelper.showToast(passTooShortMsg)
                    return@DsInputDialog
                }
                pendingEncryptedUpload = null
                onUploadToCloud(target.planId, full, pass.toCharArray())
            },
        )
    }

    pendingEncryptedRestore?.let { target ->
        DsInputDialog(
            title = stringResource(R.string.video_drafts_decrypt_title),
            label = stringResource(R.string.video_drafts_passphrase_label),
            supportingText = listOf(stringResource(R.string.video_drafts_decrypt_hint),
                remoteDraftIdentity(target, remoteDrafts)).filter(String::isNotBlank).joinToString("\n"),
            initialValue = "",
            secret = true,
            showPasswordDescription = stringResource(R.string.video_drafts_show_passphrase),
            hidePasswordDescription = stringResource(R.string.video_drafts_hide_passphrase),
            confirmLabel = stringResource(R.string.video_drafts_download_restore),
            dismissLabel = stringResource(R.string.video_drafts_cancel),
            onDismiss = { pendingEncryptedRestore = null },
            onConfirm = { value ->
                pendingEncryptedRestore = null
                onRestoreFromCloud(target, value.trim().toCharArray())
            },
        )
    }

    deletingRemoteTarget?.let { target ->
        DsConfirmDialog(
            title = stringResource(R.string.video_drafts_delete_remote_title),
            message = listOf(stringResource(R.string.video_drafts_delete_remote_message, target.planId, if (target.mode == "full") stringResource(R.string.video_drafts_mode_full) else stringResource(R.string.video_drafts_mode_light)),
                remoteDraftIdentity(target, remoteDrafts)).filter(String::isNotBlank).joinToString("\n"),
            confirmLabel = stringResource(R.string.video_bgm_delete),
            dismissLabel = stringResource(R.string.video_drafts_cancel),
            destructive = true,
            onConfirm = {
                onDeleteRemote(target)
                deletingRemoteTarget = null
            },
            onDismiss = { deletingRemoteTarget = null },
        )
    }
}

@Composable
private fun LocalDraftsList(
    sessions: List<VideoBridgeClient.SessionSummary>,
    activePlanId: String?,
    isBusy: Boolean,
    onOpenSession: (VideoBridgeClient.SessionSummary) -> Unit,
    onUploadClick: (VideoBridgeClient.SessionSummary) -> Unit,
    onRenameClick: (VideoBridgeClient.SessionSummary) -> Unit,
    onDeleteClick: (VideoBridgeClient.SessionSummary) -> Unit,
) {
    if (sessions.isEmpty()) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = AgclioDesign.spacing.xl),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                text = stringResource(R.string.video_drafts_empty_local),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        return
    }

    LazyColumn(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(max = 420.dp),
    ) {
        itemsIndexed(
            items = sessions,
            key = { _, item -> item.planId },
        ) { index, item ->
            val isCurrent = item.planId == activePlanId
            val hasSource = !item.contentUri.isNullOrBlank()
            val duration = VideoStudioUiLogic.formatShortDuration(item.outputDurationMs)
            val subtitle = buildString {
                append(stringResource(R.string.video_studio_recent_subtitle, item.activeVersion, duration, item.segmentCount))
                if (isCurrent) append(stringResource(R.string.video_drafts_current_badge))
                if (!hasSource) append(stringResource(R.string.video_drafts_source_unavailable))
            }

            DsSettingsRow(
                title = item.displayTitle,
                subtitle = subtitle,
                enabled = !isBusy,
                onClick = if (hasSource && !isCurrent) {
                    { onOpenSession(item) }
                } else {
                    null
                },
                trailing = {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xxs),
                    ) {
                        DsIconButton(
                            icon = DsRoundedIcons.Upload,
                            label = stringResource(R.string.video_drafts_action_sync_cloud),
                            enabled = !isBusy,
                            onClick = { onUploadClick(item) },
                        )
                        DsIconButton(
                            icon = DsRoundedIcons.Edit,
                            label = stringResource(R.string.video_drafts_action_rename),
                            enabled = !isBusy,
                            onClick = { onRenameClick(item) },
                        )
                        DsIconButton(
                            icon = DsRoundedIcons.Delete,
                            label = stringResource(R.string.video_bgm_delete),
                            tint = MaterialTheme.colorScheme.error,
                            enabled = !isBusy,
                            onClick = { onDeleteClick(item) },
                        )
                    }
                },
            )

            if (index < sessions.lastIndex) {
                DsHairlineDivider()
            }
        }
    }
}

@Composable
private fun CloudDraftsList(
    cloudTarget: VideoDraftCloudSync.RemoteTargetInfo?,
    remoteDrafts: List<VideoDraftCloudSync.RemoteDraftItem>,
    isCloudSyncing: Boolean,
    onRestore: (VideoDraftCloudSync.RemoteDraftItem) -> Unit,
    onDelete: (VideoDraftCloudSync.RemoteDraftItem) -> Unit,
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        if (cloudTarget == null) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = AgclioDesign.spacing.lg),
                verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
            ) {
                Text(
                    text = stringResource(R.string.video_drafts_cloud_unconfigured_title),
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = stringResource(R.string.video_drafts_cloud_unconfigured_desc),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            return@Column
        }

        if (remoteDrafts.isEmpty()) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = AgclioDesign.spacing.lg),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(
                    text = if (isCloudSyncing) stringResource(R.string.video_drafts_loading_cloud) else stringResource(R.string.video_drafts_empty_cloud),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            return@Column
        }

        val dateFormat = remember { SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()) }
        val cardColor = dsSheetCardColor()
        LazyColumn(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 380.dp),
        ) {
            itemsIndexed(
                items = remoteDrafts,
                key = { _, item -> item.remoteId },
            ) { index, item ->
                val modeLabel = if (item.mode == "full") stringResource(R.string.video_drafts_mode_full) else stringResource(R.string.video_drafts_mode_light)
                val sizeLabel = if (item.sizeBytes >= 1024 * 1024) {
                    String.format(Locale.US, "%.1f MB", item.sizeBytes / (1024.0 * 1024.0))
                } else {
                    String.format(Locale.US, "%.0f KB", (item.sizeBytes / 1024.0).coerceAtLeast(1.0))
                }
                val timeLabel = if (item.lastModifiedMs > 0L) dateFormat.format(Date(item.lastModifiedMs)) else ""
                val sub = listOf(modeLabel, if (item.encrypted) stringResource(R.string.video_drafts_encrypted_ext_hint) else stringResource(R.string.video_drafts_auto_format_hint), sizeLabel, timeLabel,
                    remoteDraftIdentity(item, remoteDrafts)).filter { it.isNotBlank() }.joinToString(" · ")

                DsGroupedListRow(
                    index = index,
                    count = remoteDrafts.size,
                    containerColor = cardColor,
                ) {
                    DsSettingsRow(
                        title = item.planId,
                        subtitle = sub,
                        enabled = !isCloudSyncing,
                        onClick = { onRestore(item) },
                        trailing = {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xxs),
                            ) {
                                DsIconButton(
                                    icon = DsRoundedIcons.Download,
                                    label = stringResource(R.string.video_drafts_download_restore),
                                    enabled = !isCloudSyncing,
                                    onClick = { onRestore(item) },
                                )
                                DsIconButton(
                                    icon = DsRoundedIcons.Delete,
                                    label = stringResource(R.string.video_drafts_delete_remote_title),
                                    tint = MaterialTheme.colorScheme.error,
                                    enabled = !isCloudSyncing,
                                    onClick = { onDelete(item) },
                                )
                            }
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun remoteDraftIdentity(item: VideoDraftCloudSync.RemoteDraftItem, items: List<VideoDraftCloudSync.RemoteDraftItem>): String =
    if (items.any { it.remoteName == item.remoteName && !it.sameSelection(item) }) stringResource(R.string.video_drafts_duplicate_id, item.remoteId) else ""
