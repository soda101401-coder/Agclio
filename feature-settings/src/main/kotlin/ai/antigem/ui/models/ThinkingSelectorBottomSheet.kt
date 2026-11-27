package ai.antigem.ui.models

import ai.antigem.ui.designsystem.DsRoundedIcons

import ai.antigem.theme.AppColors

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
import ai.antigem.ui.designsystem.DsBottomSheet
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsSegmentOption
import ai.antigem.ui.designsystem.DsSlidingSelector
import ai.antigem.ui.designsystem.DsTextField
import ai.antigem.ui.designsystem.dsGroupedCardColor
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

    DsBottomSheet(onDismiss = onDismiss) {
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
                    tint = AppColors.primary,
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

            // Sliding Level Selector
            val levelOptions = remember {
                ThinkingLevel.entries.map { level ->
                    DsSegmentOption(value = level, label = level.label)
                }
            }
            DsSlidingSelector(
                options = levelOptions,
                selected = selectedLevel,
                onSelect = { level ->
                    selectedLevel = level
                    if (level != ThinkingLevel.CUSTOM) {
                        onPreferenceSelected(ThinkingPreference(level = level))
                    }
                },
                equalWidth = true,
                contentPadding = PaddingValues(4.dp),
                itemSpacing = 2.dp,
                itemContentPadding = PaddingValues(horizontal = 6.dp, vertical = 10.dp),
                minItemHeight = 40.dp,
                textStyle = MaterialTheme.typography.labelMedium.copy(
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold
                )
            )

            Spacer(modifier = Modifier.height(12.dp))

            // Active Level Detail & Custom Budget Editor
            val isDark = isAppInDarkTheme()
            val detailBorderColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = if (isDark) 0.55f else 0.25f)
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(18.dp),
                border = BorderStroke(AntiGemDesign.borders.hairline, detailBorderColor),
                colors = CardDefaults.cardColors(containerColor = dsGroupedCardColor())
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 14.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = selectedLevel.label,
                            fontSize = 15.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurface
                        )

                        if (selectedLevel == ThinkingLevel.MEDIUM) {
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

                        Icon(
                            imageVector = DsRoundedIcons.Check,
                            contentDescription = stringResource(R.string.project_picker_bottom_sheet_selected),
                            tint = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.size(18.dp)
                        )
                    }

                    Spacer(modifier = Modifier.height(4.dp))

                    Text(
                        text = selectedLevel.description,
                        fontSize = 12.5.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )

                    if (selectedLevel == ThinkingLevel.CUSTOM) {
                        Spacer(modifier = Modifier.height(12.dp))
                        val tokens = customTokensText.toIntOrNull() ?: 0
                        val chars = tokens * 4
                        DsTextField(
                            value = customTokensText,
                            onValueChange = { customTokensText = it.filter { char -> char.isDigit() } },
                            label = stringResource(R.string.thinking_selector_bottom_sheet_token_budget_1_32_768),
                            placeholder = stringResource(R.string.thinking_selector_bottom_sheet_e_g_2048),
                            supportingText = stringResource(R.string.thinking_selector_bottom_sheet_allocates_characters_of_reasoning_capacity, chars.toString()),
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            modifier = Modifier.fillMaxWidth()
                        )

                        Spacer(modifier = Modifier.height(8.dp))

                        DsButton(
                            text = stringResource(R.string.thinking_selector_bottom_sheet_apply_custom_budget),
                            kind = DsButtonKind.PRIMARY,
                            modifier = Modifier.fillMaxWidth(),
                            onClick = {
                                val parsedTokens = (customTokensText.toIntOrNull() ?: 2048).coerceIn(1, 32768)
                                onPreferenceSelected(ThinkingPreference(level = ThinkingLevel.CUSTOM, customTokens = parsedTokens))
                                onDismiss()
                            }
                        )
                    }
                }
            }
        }
    }
}
