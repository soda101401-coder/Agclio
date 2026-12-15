package ai.antigem.ui.settings

import ai.antigem.core.resources.R
import ai.antigem.data.local.DshLocalRuntime
import ai.antigem.data.local.RuntimeEnvironment
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsButtonSize
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsDisclosureHeader
import ai.antigem.ui.designsystem.DsExpandableContent
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsStatusTone
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import kotlinx.coroutines.launch

@Composable
internal fun DshExdevPreviewControls(
    runtime: RuntimeEnvironment,
    packaged: Boolean,
    selected: Boolean,
    hasOfficial: Boolean,
    blocked: Boolean,
    onChanged: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var expanded by remember(runtime.identity) { mutableStateOf(false) }
    var busy by remember(runtime.identity) { mutableStateOf(false) }
    var confirmSwitch by remember(runtime.identity) { mutableStateOf<Boolean?>(null) }
    var feedback by remember(runtime.identity) { mutableStateOf<Pair<String, Boolean>?>(null) }
    DsDisclosureHeader(
        title = stringResource(if (selected) R.string.dsh_exdev_preview_enabled else R.string.dsh_exdev_preview_title),
        expanded = expanded,
        onToggle = { expanded = !expanded },
        compact = true,
    )
    DsExpandableContent(expanded = expanded) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = SettingsDesign.PageGutter)
                .padding(bottom = AgclioDesign.spacing.sm),
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
        ) {
            Text(
                stringResource(R.string.dsh_exdev_preview_detail),
                style = AgclioDesign.typography.rowSubtitle,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (!selected) {
                DsButton(
                    text = stringResource(if (packaged) R.string.dsh_exdev_preview_recheck else R.string.dsh_exdev_preview_prepare),
                    kind = DsButtonKind.SECONDARY,
                    size = DsButtonSize.COMPACT,
                    loading = busy,
                    enabled = !blocked && !busy,
                    onClick = {
                        busy = true
                        feedback = null
                        scope.launch {
                            try {
                                val result = DshLocalRuntime.stageExdevPreview(context, runtime)
                                feedback = if (result.isSuccess) context.getString(R.string.dsh_exdev_preview_prepared) to true
                                    else context.getString(R.string.dsh_exdev_preview_failed,
                                        result.exceptionOrNull()?.message.orEmpty()) to false
                                onChanged()
                            } finally { busy = false }
                        }
                    },
                )
            }
            if (packaged || selected) {
                DsButton(
                    text = stringResource(if (selected) R.string.dsh_exdev_preview_rollback else R.string.dsh_exdev_preview_activate),
                    kind = DsButtonKind.SECONDARY,
                    size = DsButtonSize.COMPACT,
                    enabled = !blocked && !busy && (selected || hasOfficial),
                    onClick = { confirmSwitch = !selected },
                )
                if (!selected && !hasOfficial) {
                    Text(
                        stringResource(R.string.dsh_exdev_preview_requires_official),
                        style = AgclioDesign.typography.rowSubtitle,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            feedback?.let { (message, ok) ->
                DsHintBanner(text = message, tone = if (ok) DsStatusTone.SUCCESS else DsStatusTone.DANGER)
            }
        }
    }
    confirmSwitch?.let { enable ->
        DsConfirmDialog(
            title = stringResource(if (enable) R.string.dsh_exdev_preview_activate else R.string.dsh_exdev_preview_rollback),
            message = stringResource(if (enable) R.string.dsh_exdev_preview_activate_detail else R.string.dsh_exdev_preview_rollback_detail),
            confirmLabel = stringResource(if (enable) R.string.dsh_exdev_preview_activate else R.string.dsh_exdev_preview_rollback),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            destructive = false,
            onDismiss = { confirmSwitch = null },
            onConfirm = {
                confirmSwitch = null
                busy = true
                feedback = null
                scope.launch {
                    try {
                        val result = DshLocalRuntime.selectExdevPreview(context, runtime, enable)
                        feedback = if (result.isSuccess) context.getString(R.string.dsh_exdev_preview_selected) to true
                            else context.getString(R.string.dsh_exdev_preview_failed,
                                result.exceptionOrNull()?.message.orEmpty()) to false
                        onChanged()
                    } finally { busy = false }
                }
            },
        )
    }
}
