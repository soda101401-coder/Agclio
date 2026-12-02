package ai.antigem.ui.chat

import ai.antigem.data.local.LocalServerManager
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.remote.services.AgyTrajectoryReview
import ai.antigem.ui.components.FileDiffCard
import ai.antigem.ui.designsystem.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException

@Composable
internal fun AgyHubReviewDialog(conversationId: String, onDismiss: () -> Unit) {
    val endpoint = AuthPreferences.currentHubUrl
    val owner by LocalServerManager.agyHubPreviewStatus.collectAsState()
    var result by remember(conversationId, endpoint, owner.hostGeneration, owner.generation, owner.accountRevision) {
        mutableStateOf<AgyTrajectoryReview.Snapshot?>(null)
    }
    var error by remember(conversationId, endpoint, owner.hostGeneration, owner.generation, owner.accountRevision) {
        mutableStateOf<String?>(null)
    }
    var revision by remember { mutableIntStateOf(0) }
    LaunchedEffect(conversationId, endpoint, owner.hostGeneration, owner.generation, owner.accountRevision, revision) {
        result = null
        error = null
        try {
            result = AgyTrajectoryReview.read(conversationId, endpoint).getOrThrow()
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { error = "未能读取原生会话变更。此版本可能不支持该接口。" }
    }
    val loading = result == null && error == null
    DsContentDialog(onDismiss = onDismiss) {
        Column(Modifier.fillMaxWidth().padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("会话变更审阅", style = MaterialTheme.typography.titleLarge)
            DsHintBanner(text = "来源：当前 Hub 原生轨迹。只读前后内容预览，不代表当前工作区全部改动，也不执行文件恢复。")
            Column(Modifier.fillMaxWidth().heightIn(max = 400.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (loading) DsLoadingRow(label = "读取原生变更…")
                error?.let { DsHintBanner(text = it, tone = DsStatusTone.DANGER) }
                result?.let { snapshot ->
                    if (snapshot.block.entries.isEmpty()) DsEmptyState(icon = DsRoundedIcons.Diff,
                        title = "未返回可预览的文件", subtitle = "不代表工作区无变更。", kind = DsEmptyStateKind.INLINE)
                    else FileDiffCard(snapshot.block)
                    if (snapshot.omitted > 0) DsHintBanner(text = "另有 ${snapshot.omitted} 项无法安全预览（内容超限、缺失或重复）。", tone = DsStatusTone.WARNING)
                    if (snapshot.unavailable.isNotEmpty()) {
                        DsHintBanner(text = "部分文件未由 Hub 提供：\n" + snapshot.unavailable.joinToString("\n"), tone = DsStatusTone.WARNING)
                    }
                }
            }
            DsActionGroup(actions = listOf(
                DsAction("刷新", { result = null; error = null; revision++ }, DsButtonKind.TEXT,
                    enabled = !loading, leadingIcon = DsRoundedIcons.Refresh),
                DsAction("关闭", onDismiss, DsButtonKind.PRIMARY)
            ))
        }
    }
}
