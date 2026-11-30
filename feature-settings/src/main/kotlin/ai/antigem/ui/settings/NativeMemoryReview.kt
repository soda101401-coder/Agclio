package ai.antigem.ui.settings

import ai.antigem.data.memory.MemoryBridgeClient
import ai.antigem.data.memory.NativeMemoryOrigin
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import kotlinx.coroutines.CancellationException

/** A source review is a read-only comparison of the displayed native snapshot.
 * The actual import independently refreshes the native source and storage scope.
 */
internal data class NativeMemoryReviewState(
    val loading: Boolean = true,
    val copies: List<NativeMemoryOrigin.Review> = emptyList(),
    val error: String? = null
) {
    val ready: Boolean get() = !loading && error == null
}

@Composable
internal fun rememberNativeMemoryReview(origin: NativeMemoryOrigin, project: String?,
    sourceText: String, storageScope: String): NativeMemoryReviewState {
    var state by remember(origin, project, storageScope) { mutableStateOf(NativeMemoryReviewState()) }
    LaunchedEffect(origin, project, storageScope) {
        state = NativeMemoryReviewState()
        try {
            fun verify() {
                check(!AuthPreferences.isRemoteEndpoint() && !AuthPreferences.currentRemoteMode &&
                    MemoryBridgeClient.storageScope() == storageScope) { "运行环境已切换，请关闭后重新读取。" }
            }
            verify()
            val notes = MemoryBridgeClient.list(storageScope).getOrThrow().second
            verify()
            state = NativeMemoryReviewState(loading = false, copies = origin.review(notes, project, sourceText))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            state = NativeMemoryReviewState(loading = false, error = failure.message ?: "无法检查公共副本。")
        }
    }
    return state
}

@Composable
internal fun NativeMemoryReviewContent(state: NativeMemoryReviewState) {
    if (state.loading) {
        DsLoadingRow("正在核对同源公共记忆…")
        return
    }
    state.error?.let {
        DsHintBanner(text = it, tone = DsStatusTone.DANGER)
        return
    }
    if (state.copies.isEmpty()) {
        Text("未发现具有可核验来源记录的同源公共记忆。")
        return
    }
    val changed = state.copies.count { it.sourceChanged }
    val edited = state.copies.count { it.publicEdited }
    DsHintBanner(text = "发现 ${state.copies.size} 条同源公共记忆；来源变化 $changed 条，公共副本已编辑 $edited 条。原有副本保持不变，只有新的原文片段才会新增。")
    var expanded by remember(state.copies) { mutableStateOf(false) }
    DsButton(text = if (expanded) "收起来源对照" else "查看来源对照",
        kind = DsButtonKind.TEXT, onClick = { expanded = !expanded })
    if (expanded) {
        state.copies.take(20).forEach { copy ->
            Text(copy.name + " · " + (if (copy.sourceChanged) "来源版本变化" else "来源版本一致") +
                (if (copy.publicEdited) " · 副本已编辑" else " · 副本未编辑") +
                when (copy.originalExcerptPresent) {
                    true -> " · 原文仍存在"
                    false -> " · 未找到原文"
                    null -> " · 原文状态未知"
                })
        }
        if (state.copies.size > 20) Text("其余 ${state.copies.size - 20} 条请在公共记忆中查看。")
    }
}
