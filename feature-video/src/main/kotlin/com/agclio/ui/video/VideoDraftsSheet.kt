package com.agclio.ui.video

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.agclio.core.video.VideoBridgeClient
import com.agclio.theme.AgclioDesign
import com.agclio.ui.designsystem.DsBottomSheet
import com.agclio.ui.designsystem.DsConfirmDialog
import com.agclio.ui.designsystem.DsIconButton
import com.agclio.ui.designsystem.DsInputDialog
import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.ui.designsystem.DsSettingsRow

/**
 * Full draft box bottom sheet: lists all persisted video editing sessions,
 * supports switching, renaming, and deleting sessions (including externalized
 * contact sheet blobs on disk).
 */
@Composable
internal fun VideoDraftsSheet(
    sessions: List<VideoBridgeClient.SessionSummary>,
    activePlanId: String?,
    isBusy: Boolean,
    onOpenSession: (VideoBridgeClient.SessionSummary) -> Unit,
    onRenameSession: (planId: String, newTitle: String) -> Unit,
    onDeleteSession: (planId: String) -> Unit,
    onDismiss: () -> Unit,
) {
    var renamingTarget by remember { mutableStateOf<VideoBridgeClient.SessionSummary?>(null) }
    var deletingTarget by remember { mutableStateOf<VideoBridgeClient.SessionSummary?>(null) }

    DsBottomSheet(
        onDismiss = onDismiss,
        title = "草稿箱",
        subtitle = "共 ${sessions.size} 个工程",
    ) {
        if (sessions.isEmpty()) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = AgclioDesign.spacing.xl),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
            ) {
                Text(
                    text = "暂无已保存草稿",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        } else {
            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 460.dp),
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
                            {
                                onOpenSession(item)
                                onDismiss()
                            }
                        } else {
                            null
                        },
                        trailing = {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xxs),
                            ) {
                                DsIconButton(
                                    icon = DsRoundedIcons.Edit,
                                    label = "重命名",
                                    enabled = !isBusy,
                                    onClick = { renamingTarget = item },
                                )
                                DsIconButton(
                                    icon = DsRoundedIcons.Delete,
                                    label = "删除",
                                    tint = MaterialTheme.colorScheme.error,
                                    enabled = !isBusy,
                                    onClick = { deletingTarget = item },
                                )
                            }
                        },
                    )

                    if (index < sessions.lastIndex) {
                        HorizontalDivider(
                            thickness = AgclioDesign.stroke.hairline,
                            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
                        )
                    }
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
}
