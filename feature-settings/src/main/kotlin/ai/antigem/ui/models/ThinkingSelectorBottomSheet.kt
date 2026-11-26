package ai.antigem.ui.models

import ai.antigem.core.resources.R
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Psychology
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ai.antigem.theme.AntiGemDesign
import ai.antigem.theme.isAppInDarkTheme
import androidx.compose.ui.graphics.Color
import ai.antigem.domain.model.ThinkingLevel
import ai.antigem.domain.model.ThinkingPreference
import ai.antigem.theme.ClaudeDarkSurface
import ai.antigem.theme.ClaudeTerracotta
import ai.antigem.ui.designsystem.dsGroupedCanvasColor
import ai.antigem.ui.designsystem.dsGroupedCardColor
import ai.antigem.ui.designsystem.dsHighContrastFill
import ai.antigem.ui.designsystem.dsOnHighContrastFill
import ai.antigem.ui.designsystem.dsSoftSelectedFill

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ThinkingSelectorBottomSheet(
    currentPreference: ThinkingPreference,
    onPreferenceSelected: (ThinkingPreference) -> Unit,
    onDismiss: () -> Unit
) {
    var selectedLevel by remember { mutableStateOf(currentPreference.level) }
    var customTokensText by remember { mutableStateOf(currentPreference.customTokens.toString()) }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        containerColor = dsGroupedCanvasColor(),
        tonalElevation = 0.dp,
        dragHandle = { BottomSheetDefaults.DragHandle() },
        shape = RoundedCornerShape(topStart = AntiGemDesign.radii.sheet, topEnd = AntiGemDesign.radii.sheet)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp)
                .padding(bottom = 32.dp)
        ) {
            // Header
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    imageVector = Icons.Outlined.Psychology,
                    contentDescription = null,
                    tint = ClaudeTerracotta,
                    modifier = Modifier.size(24.dp)
                )
                Spacer(modifier = Modifier.width(10.dp))
                Column {
                    Text(
                        text = stringResource(R.string.thinking_selector_bottom_sheet_thinking_reasoning_level),
                        fontSize = 18.sp,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = stringResource(R.string.thinking_selector_bottom_sheet_configure_reasoning_depth_and_token_budget),
                        fontSize = 13.sp,
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
                    )
                }
            }

            Spacer(modifier = Modifier.height(16.dp))

            // Level Options
            ThinkingLevel.values().forEach { level ->
                val isDark = isAppInDarkTheme()
                val isSelected = selectedLevel == level
                val borderColor = if (isSelected) MaterialTheme.colorScheme.onSurface.copy(alpha = 0.22f)
                else MaterialTheme.colorScheme.outlineVariant.copy(alpha = if (isDark) 0.55f else 0.25f)
                val bgColor = if (isSelected) dsSoftSelectedFill() else dsGroupedCardColor()

                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 4.dp)
                        .clip(RoundedCornerShape(18.dp))
                        .clickable {
                            selectedLevel = level
                            if (level != ThinkingLevel.CUSTOM) {
                                onPreferenceSelected(ThinkingPreference(level = level))
                                onDismiss()
                            }
                        },
                    shape = RoundedCornerShape(18.dp),
                    border = BorderStroke(if (isSelected) 1.dp else AntiGemDesign.borders.hairline, borderColor),
                    colors = CardDefaults.cardColors(containerColor = bgColor)
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 12.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = level.label,
                                fontSize = 15.5.sp,
                                fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                                color = MaterialTheme.colorScheme.onSurface
                            )

                            if (level == ThinkingLevel.MEDIUM) {
                                Spacer(modifier = Modifier.width(8.dp))
                                Box(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(AntiGemDesign.radii.pill))
                                        .background(dsSoftSelectedFill())
                                        .padding(horizontal = 8.dp, vertical = 2.dp)
                                ) {
                                    Text(
                                        text = "默认",
                                        fontSize = 10.5.sp,
                                        fontWeight = FontWeight.Medium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }

                            Spacer(modifier = Modifier.weight(1f))

                            if (isSelected) {
                                Icon(
                                    imageVector = Icons.Outlined.Check,
                                    contentDescription = stringResource(R.string.project_picker_bottom_sheet_selected),
                                    tint = MaterialTheme.colorScheme.onSurface,
                                    modifier = Modifier.size(20.dp)
                                )
                            }
                        }

                        Spacer(modifier = Modifier.height(2.dp))

                        Text(
                            text = level.description,
                            fontSize = 12.5.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )

                        // Custom Token Input Field
                        if (level == ThinkingLevel.CUSTOM && isSelected) {
                            Spacer(modifier = Modifier.height(10.dp))
                            OutlinedTextField(
                                value = customTokensText,
                                onValueChange = { customTokensText = it.filter { char -> char.isDigit() } },
                                shape = RoundedCornerShape(14.dp),
                                label = { Text(stringResource(R.string.thinking_selector_bottom_sheet_token_budget_1_32_768)) },
                                placeholder = { Text(stringResource(R.string.thinking_selector_bottom_sheet_e_g_2048)) },
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth(),
                                supportingText = {
                                    val tokens = customTokensText.toIntOrNull() ?: 0
                                    val chars = tokens * 4
                                    Text(stringResource(R.string.thinking_selector_bottom_sheet_allocates_characters_of_reasoning_capacity, chars.toString()))
                                }
                            )

                            Spacer(modifier = Modifier.height(8.dp))

                            Button(
                                onClick = {
                                    val tokens = (customTokensText.toIntOrNull() ?: 2048).coerceIn(1, 32768)
                                    onPreferenceSelected(ThinkingPreference(level = ThinkingLevel.CUSTOM, customTokens = tokens))
                                    onDismiss()
                                },
                                modifier = Modifier.fillMaxWidth(),
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = dsHighContrastFill(),
                                    contentColor = dsOnHighContrastFill()
                                ),
                                shape = RoundedCornerShape(AntiGemDesign.radii.pill)
                            ) {
                                Text(stringResource(R.string.thinking_selector_bottom_sheet_apply_custom_budget), fontWeight = FontWeight.SemiBold)
                            }
                        }
                    }
                }
            }
        }
    }
}
