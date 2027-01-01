package com.agclio.ui.video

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
import com.agclio.ui.designsystem.DsHairlineDivider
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
        "本地 ${sessions.size} 个工程"
    } else if (cloudTarget != null) {
        "${cloudTarget.providerLabel} · ${cloudTarget.locationLabel}"
    } else {
        "未配置云端存储"
    }

    DsBottomSheet(
        onDismiss = onDismiss,
        title = "草稿箱",
        subtitle = subtitleText,
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
        ) {
            DsSlidingSelector(
                options = listOf(
                    DsSegmentOption(DraftsSheetTab.LOCAL, "本地草稿"),
                    DsSegmentOption(DraftsSheetTab.CLOUD, "云端同步"),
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
                        onRefresh = onRefreshCloud,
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
            title = "重命名草稿",
            initialValue = target.title?.takeIf { it.isNotBlank() } ?: target.fileName,
            confirmLabel = "保存",
            dismissLabel = "取消",
            placeholder = "输入草稿名称，留空恢复原文件名",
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
            title = "删除草稿",
            message = "将删除“${target.displayTitle}”及已生成的镜头拼图，不影响相册原视频。",
            confirmLabel = "删除",
            dismissLabel = "取消",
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
                        text = "同步草稿到云端",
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
                    text = "轻工程包仅含时间线、字幕、配音、拼图与配置；完整包连同原视频打包。两种均先以你的口令加密，换机时输入相同口令恢复。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                DsSheetCardGroup(count = 2) { index ->
                    when (index) {
                        0 -> DsSheetActionRow(
                            title = "上传轻工程包（推荐）",
                            subtitle = "仅同步时间线、字幕、配音与配置",
                            icon = DsRoundedIcons.Cloud,
                            onClick = {
                                pendingEncryptedUpload = target to false
                                uploadingTarget = null
                            },
                        )
                        else -> DsSheetActionRow(
                            title = "上传完整包（含原视频）",
                            subtitle = "连同原始视频素材一并加密备份",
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
        DsInputDialog(
            title = "设置草稿加密口令",
            label = "备份口令（至少 8 位）",
            supportingText = "口令仅用于本次加密，不会保存在设备或上传到云端。请记住口令，换机恢复时需要使用。",
            initialValue = "",
            secret = true,
            showPasswordDescription = "显示口令",
            hidePasswordDescription = "隐藏口令",
            confirmLabel = "加密并上传",
            dismissLabel = "取消",
            onDismiss = { pendingEncryptedUpload = null },
            onConfirm = { value ->
                val pass = value.trim()
                if (pass.length < 8) {
                    com.agclio.ui.components.AppToastHelper.showToast("口令至少需要 8 位字符")
                    return@DsInputDialog
                }
                pendingEncryptedUpload = null
                onUploadToCloud(target.planId, full, pass.toCharArray())
            },
        )
    }

    pendingEncryptedRestore?.let { target ->
        DsInputDialog(
            title = "输入草稿解密口令",
            label = "备份口令",
            supportingText = listOf("使用上传时的口令解密草稿。口令不会被保存。",
                remoteDraftIdentity(target, remoteDrafts)).filter(String::isNotBlank).joinToString("\n"),
            initialValue = "",
            secret = true,
            showPasswordDescription = "显示口令",
            hidePasswordDescription = "隐藏口令",
            confirmLabel = "下载并恢复",
            dismissLabel = "取消",
            onDismiss = { pendingEncryptedRestore = null },
            onConfirm = { value ->
                pendingEncryptedRestore = null
                onRestoreFromCloud(target, value.trim().toCharArray())
            },
        )
    }

    deletingRemoteTarget?.let { target ->
        DsConfirmDialog(
            title = "删除云端草稿",
            message = listOf("将从云端存储移除 ${target.planId}（${if (target.mode == "full") "完整包" else "轻工程包"}），不影响本机草稿。",
                remoteDraftIdentity(target, remoteDrafts)).filter(String::isNotBlank).joinToString("\n"),
            confirmLabel = "删除",
            dismissLabel = "取消",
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
                text = "暂无已保存草稿",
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
                append("v${item.activeVersion} · $duration · ${item.segmentCount} 段")
                if (isCurrent) append(" · 当前")
                if (!hasSource) append(" · 原视频不可用")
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
                            label = "同步到云端",
                            enabled = !isBusy,
                            onClick = { onUploadClick(item) },
                        )
                        DsIconButton(
                            icon = DsRoundedIcons.Edit,
                            label = "重命名",
                            enabled = !isBusy,
                            onClick = { onRenameClick(item) },
                        )
                        DsIconButton(
                            icon = DsRoundedIcons.Delete,
                            label = "删除",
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
    onRefresh: () -> Unit,
    onRestore: (VideoDraftCloudSync.RemoteDraftItem) -> Unit,
    onDelete: (VideoDraftCloudSync.RemoteDraftItem) -> Unit,
) {
    if (cloudTarget == null) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = AgclioDesign.spacing.lg),
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
        ) {
            Text(
                text = "尚未配置云端存储",
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = "请前往「设置 → 备份与云端」配置 Cloudflare R2 / S3 或 WebDAV（支持坚果云、NAS 或 Alist 挂载的谷歌云盘），即可零成本跨设备同步视频草稿。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        return
    }

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.End,
    ) {
        DsButton(
            text = if (isCloudSyncing) "同步中…" else "刷新云端",
            onClick = onRefresh,
            kind = DsButtonKind.SECONDARY,
            size = DsButtonSize.COMPACT,
            enabled = !isCloudSyncing,
        )
    }

    if (remoteDrafts.isEmpty()) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = AgclioDesign.spacing.lg),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                text = if (isCloudSyncing) "正在加载云端草稿…" else "云端暂无草稿，可在「本地草稿」点上传按钮同步",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        return
    }

    val dateFormat = remember { SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()) }
    LazyColumn(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(max = 380.dp),
    ) {
        itemsIndexed(
            items = remoteDrafts,
            key = { _, item -> item.remoteId },
        ) { index, item ->
            val modeLabel = if (item.mode == "full") "完整包" else "轻工程包"
            val sizeLabel = if (item.sizeBytes >= 1024 * 1024) {
                String.format(Locale.US, "%.1f MB", item.sizeBytes / (1024.0 * 1024.0))
            } else {
                String.format(Locale.US, "%.0f KB", (item.sizeBytes / 1024.0).coerceAtLeast(1.0))
            }
            val timeLabel = if (item.lastModifiedMs > 0L) dateFormat.format(Date(item.lastModifiedMs)) else ""
            val sub = listOf(modeLabel, if (item.encrypted) "加密后缀（恢复时验证）" else "恢复时识别格式", sizeLabel, timeLabel,
                remoteDraftIdentity(item, remoteDrafts)).filter { it.isNotBlank() }.joinToString(" · ")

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
                            label = "下载并恢复",
                            enabled = !isCloudSyncing,
                            onClick = { onRestore(item) },
                        )
                        DsIconButton(
                            icon = DsRoundedIcons.Delete,
                            label = "删除云端草稿",
                            tint = MaterialTheme.colorScheme.error,
                            enabled = !isCloudSyncing,
                            onClick = { onDelete(item) },
                        )
                    }
                },
            )

            if (index < remoteDrafts.lastIndex) {
                DsHairlineDivider()
            }
        }
    }
}

private fun remoteDraftIdentity(item: VideoDraftCloudSync.RemoteDraftItem, items: List<VideoDraftCloudSync.RemoteDraftItem>): String =
    if (items.any { it.remoteName == item.remoteName && !it.sameSelection(item) }) "同名草稿 ID：${item.remoteId}" else ""
