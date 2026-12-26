package ai.antigem.ui.chat

import ai.antigem.core.resources.R
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.designsystem.DsBottomSheet
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsMorphingContent
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSheetHeader
import ai.antigem.ui.designsystem.DsSheetScrollColumn
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsIconButton
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource

/** Same-sheet terminal detail navigation. Each provider retains its own native operations. */
@Composable
internal fun <T : Any> ChatNativeTerminalPanel(
    title: String,
    terminal: T?,
    terminalKey: (T) -> String,
    busy: Boolean,
    notice: String?,
    noticeTone: DsStatusTone,
    onShowList: () -> Unit,
    onRefresh: () -> Unit,
    onDismiss: () -> Unit,
    listContent: @Composable ColumnScope.() -> Unit,
    detailContent: @Composable ColumnScope.(T) -> Unit,
) {
    val scrollState = rememberSaveableStateHolder()
    DsBottomSheet(onDismiss = onDismiss) {
        BackHandler(enabled = terminal != null, onBack = onShowList)
        DsSheetHeader(
            title = title,
            modifier = Modifier.padding(horizontal = AgclioDesign.spacing.lg),
            leading = if (terminal != null) {
                {
                    DsIconButton(
                        icon = DsRoundedIcons.Back,
                        label = stringResource(R.string.chat_app_skill_back),
                        onClick = onShowList,
                    )
                }
            } else null,
            actions = if (terminal == null) {
                {
                    DsIconButton(
                        icon = DsRoundedIcons.Refresh,
                        label = stringResource(R.string.agent_sheet_ui_refresh),
                        enabled = !busy,
                        loading = busy,
                        onClick = onRefresh,
                    )
                }
            } else null,
        )
        notice?.let {
            DsHintBanner(
                text = it,
                tone = noticeTone,
                modifier = Modifier.padding(horizontal = AgclioDesign.spacing.lg),
            )
        }
        DsMorphingContent(
            targetState = terminal,
            modifier = Modifier.fillMaxWidth(),
            direction = { _, to -> if (to == null) -1 else 1 },
            contentKey = { entry -> entry?.let { "detail:${terminalKey(it)}" } ?: "list" },
            label = "native_terminal_detail",
        ) { entry ->
            scrollState.SaveableStateProvider(entry?.let { "detail:${terminalKey(it)}" } ?: "list") {
                DsSheetScrollColumn(
                    contentPadding = PaddingValues(
                        horizontal = AgclioDesign.spacing.lg,
                        vertical = AgclioDesign.spacing.sm,
                    ),
                    verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
                ) {
                    if (entry == null) listContent() else detailContent(entry)
                }
            }
        }
    }
}
