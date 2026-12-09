package ai.antigem.ui.models

import ai.antigem.ui.designsystem.DsSlidingSelectorSize
import ai.antigem.ui.designsystem.DsRoundedIcons

import ai.antigem.theme.AppColors

import ai.antigem.core.resources.R
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.outlined.Check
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
import ai.antigem.ui.designsystem.DsContentDialog
import androidx.compose.ui.window.DialogProperties
import ai.antigem.ui.designsystem.DsCard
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

    DsContentDialog(
        onDismiss = onDismiss,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(20.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    imageVector = DsRoundedIcons.Reasoning,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(20.dp)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = stringResource(R.string.thinking_selector_bottom_sheet_thinking_reasoning_level),
                    style = AntiGemDesign.typography.pageTitle,
                    color = MaterialTheme.colorScheme.onSurface
                )
            }

            Spacer(modifier = Modifier.height(14.dp))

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
                        onDismiss()
                    }
                },
                equalWidth = true,
                size = DsSlidingSelectorSize.Compact,
                itemContentPadding = PaddingValues(horizontal = 6.dp, vertical = DsSlidingSelectorSize.Compact.verticalPadding)
            )

            if (selectedLevel == ThinkingLevel.CUSTOM) {
                Spacer(modifier = Modifier.height(14.dp))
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

                Spacer(modifier = Modifier.height(10.dp))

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
