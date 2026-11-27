package ai.antigem.ui.components

import ai.antigem.ui.designsystem.DsRoundedIcons

import ai.antigem.theme.AntiGemDesign
import ai.antigem.theme.AppColors
import ai.antigem.core.resources.R
import ai.antigem.ui.designsystem.DsActionPair
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsActionItem
import androidx.compose.foundation.selection.selectableGroup
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.dsGroupedCardColor
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import ai.antigem.domain.model.AiModel

@Composable
fun SummaryModelPickerDialog(
    availableModels: List<AiModel>,
    currentChatModelId: String = "",
    defaultModelId: String = "always_ask",
    errorMessage: String? = null,
    onSelectModel: (String) -> Unit,
    onDismiss: () -> Unit
) {
    var selectedModelId by remember {
        mutableStateOf(
            if (currentChatModelId.isNotBlank() && availableModels.any { it.id == currentChatModelId }) {
                currentChatModelId
            } else if (defaultModelId != "always_ask" && availableModels.any { it.id == defaultModelId }) {
                defaultModelId
            } else {
                availableModels.firstOrNull()?.id ?: ""
            }
        )
    }

    Dialog(onDismissRequest = onDismiss) {
        Surface(
            shape = RoundedCornerShape(AntiGemDesign.radii.sheet),
            color = dsGroupedCardColor(),
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = (androidx.compose.ui.platform.LocalConfiguration.current.screenHeightDp * 0.75f).dp)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(AntiGemDesign.spacing.lg)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = DsRoundedIcons.Agent,
                        contentDescription = null,
                        tint = AppColors.primary,
                        modifier = Modifier.size(DsRoundedIcons.popoverSize)
                    )
                    Spacer(modifier = Modifier.width(AntiGemDesign.spacing.sm))
                    Text(
                        text = stringResource(R.string.summary_model_picker_dialog_summarize_conversation),
                        style = MaterialTheme.typography.titleLarge,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }

                Spacer(modifier = Modifier.height(AntiGemDesign.spacing.xs))
                Text(
                    text = stringResource(R.string.summary_model_picker_dialog_select_model_for_summarization),
                    style = AntiGemDesign.typography.rowSubtitle,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                if (errorMessage != null) {
                    Spacer(modifier = Modifier.height(AntiGemDesign.spacing.sm))
                    DsHintBanner(
                        text = stringResource(R.string.summary_model_picker_dialog_failed, errorMessage.toString()),
                        icon = Icons.Outlined.ErrorOutline,
                        tone = DsStatusTone.DANGER
                    )
                }

                Spacer(modifier = Modifier.height(AntiGemDesign.spacing.sm))

                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f, fill = false)
                        .selectableGroup(),
                    verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.xxs)
                ) {
                    items(availableModels) { model ->
                        val isSelected = model.id == selectedModelId

                        DsActionItem(
                            text = { Text(model.displayName) },
                            selected = isSelected,
                            onClick = { selectedModelId = model.id }
                        )
                    }
                }

                Spacer(modifier = Modifier.height(AntiGemDesign.spacing.md))

                DsActionPair(
                    secondaryLabel = stringResource(R.string.accounts_ui_cancel),
                    primaryLabel = stringResource(R.string.summary_model_picker_dialog_start_summarize),
                    onSecondary = onDismiss,
                    onPrimary = { onSelectModel(selectedModelId) },
                    primaryEnabled = availableModels.any { it.id == selectedModelId }
                )
            }
        }
    }
}
