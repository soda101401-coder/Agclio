package ai.antigem.ui.chat

import ai.antigem.data.local.LocalServerManager
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.remote.services.AgyTrajectoryReview
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.components.FileDiffCard
import ai.antigem.ui.designsystem.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AgyHubReviewDialog(conversationId: String, onDismiss: () -> Unit) {
    val endpoint = AuthPreferences.currentHubUrl
    val owner by LocalServerManager.agyHubPreviewStatus.collectAsStateWithLifecycle()
    var retryNonce by remember(conversationId, endpoint) { mutableIntStateOf(0) }
    var result by remember(conversationId, endpoint, owner.hostGeneration, owner.generation, owner.accountRevision, retryNonce) {
        mutableStateOf<AgyTrajectoryReview.Snapshot?>(null)
    }
    var error by remember(conversationId, endpoint, owner.hostGeneration, owner.generation, owner.accountRevision, retryNonce) {
        mutableStateOf<String?>(null)
    }
    LaunchedEffect(conversationId, endpoint, owner.hostGeneration, owner.generation, owner.accountRevision, retryNonce) {
        result = null
        error = null
        try {
            result = AgyTrajectoryReview.read(conversationId, endpoint).getOrThrow()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            error = "未能读取原生会话变更。此版本可能不支持该接口。"
        }
    }
    val loading = result == null && error == null
    val subtitle = result?.let { snapshot ->
        if (snapshot.block.entries.isNotEmpty()) "${snapshot.block.entries.size} 个文件" else null
    }
    DsBottomSheet(onDismiss = onDismiss, skipPartiallyExpanded = true) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .dsSheetHeightCap(0.84f)
                .padding(horizontal = AgclioDesign.spacing.lg)
                .padding(bottom = AgclioDesign.spacing.lg),
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)
        ) {
            DsSheetHeader(
                title = "会话变更审阅",
                subtitle = subtitle
            )
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f, fill = false)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
            ) {
                if (loading) DsLoadingRow(label = "读取原生变更…")
                error?.let {
                    DsHintBanner(
                        text = it,
                        tone = DsStatusTone.DANGER,
                        actionLabel = "重试",
                        onAction = { retryNonce++ }
                    )
                }
                result?.let { snapshot ->
                    if (snapshot.block.entries.isEmpty()) {
                        DsEmptyState(
                            icon = DsRoundedIcons.Diff,
                            title = "未返回可预览的文件",
                            subtitle = "不代表工作区无变更。",
                            kind = DsEmptyStateKind.INLINE
                        )
                    } else {
                        FileDiffCard(snapshot.block, initiallyExpanded = true)
                    }
                    if (snapshot.omitted > 0) {
                        DsHintBanner(
                            text = "另有 ${snapshot.omitted} 项无法安全预览（内容超限、缺失或重复）。",
                            tone = DsStatusTone.WARNING
                        )
                    }
                    if (snapshot.unavailable.isNotEmpty()) {
                        DsHintBanner(
                            text = "部分文件未由 Hub 提供：\n" + snapshot.unavailable.joinToString("\n"),
                            tone = DsStatusTone.WARNING
                        )
                    }
                }
                DsSectionFooter(text = "来源：当前 Hub 原生轨迹。只读前后内容预览，不代表当前工作区全部改动，也不执行文件恢复。")
            }
        }
    }
}
