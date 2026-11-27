package ai.antigem.ui.components

import ai.antigem.ui.designsystem.DsRoundedIcons

import ai.antigem.theme.AntiGemDesign
import ai.antigem.theme.AppColors
import ai.antigem.core.resources.R
import ai.antigem.ui.designsystem.DsActionPair
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsRadioButton
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.dsGroupedCardColor
import ai.antigem.ui.designsystem.dsSoftSelectedFill
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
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
                .fillMaxWidth(0.92f)
                .fillMaxHeight(0.65f)
                .padding(16.dp)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(18.dp)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = DsRoundedIcons.Agent,
                        contentDescription = null,
                        tint = AppColors.primary,
                        modifier = Modifier.size(20.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = stringResource(R.string.summary_model_picker_dialog_summarize_conversation),
                        fontSize = 17.sp,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }

                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = stringResource(R.string.summary_model_picker_dialog_select_model_for_summarization),
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                if (errorMessage != null) {
                    Spacer(modifier = Modifier.height(8.dp))
                    DsHintBanner(
                        text = stringResource(R.string.summary_model_picker_dialog_failed, errorMessage.toString()),
                        icon = Icons.Outlined.ErrorOutline,
                        tone = DsStatusTone.DANGER
                    )
                }

                Spacer(modifier = Modifier.height(10.dp))

                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    items(availableModels) { model ->
                        val isSelected = model.id == selectedModelId

                        Surface(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(AntiGemDesign.radii.md))
                                .clickable { selectedModelId = model.id },
                            shape = RoundedCornerShape(AntiGemDesign.radii.md),
                            color = if (isSelected) dsSoftSelectedFill() else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f),
                            border = BorderStroke(
                                AntiGemDesign.borders.hairline,
                                if (isSelected) MaterialTheme.colorScheme.onSurface.copy(alpha = 0.25f) else MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)
                            )
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 10.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                DsRadioButton(
                                    selected = isSelected,
                                    onClick = { selectedModelId = model.id }
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(
                                    text = model.displayName,
                                    fontSize = 13.5.sp,
                                    fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                            }
                        }
                    }
                }

                Spacer(modifier = Modifier.height(12.dp))

                DsActionPair(
                    secondaryLabel = stringResource(R.string.accounts_ui_cancel),
                    primaryLabel = stringResource(R.string.summary_model_picker_dialog_start_summarize),
                    onSecondary = onDismiss,
                    onPrimary = { onSelectModel(selectedModelId) }
                )
            }
        }
    }
}
