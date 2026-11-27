package ai.antigem.ui.designsystem

import ai.antigem.theme.AntiGemDesign
import ai.antigem.theme.AppColors
import ai.antigem.theme.DesignSystemShowcase
import ai.antigem.theme.GeminiTheme
import android.content.res.Configuration
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.tooling.preview.Preview

@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Preview(name = "Interactions · Light", widthDp = 400, showBackground = true)
@Preview(name = "Interactions · Dark", widthDp = 400, uiMode = Configuration.UI_MODE_NIGHT_YES, showBackground = true)
@Composable
@OptIn(ExperimentalMaterial3Api::class)
private fun InteractionPreview() {
    val isDark = LocalConfiguration.current.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
    GeminiTheme(darkTheme = isDark) {
        Surface(color = MaterialTheme.colorScheme.background) {
            Column(
                modifier = Modifier.padding(AntiGemDesign.spacing.md),
                verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.md)
            ) {
                DesignSystemShowcase()
                var selection by rememberSaveable { mutableStateOf("chat") }
                DsSegmentedSelector(
                    options = listOf("chat" to "Chat", "history" to "Recent activity", "files" to "Files"),
                    selected = selection,
                    accent = AppColors.primary,
                    onSelect = { selection = it },
                    equalWidth = false
                )
                SettingsRowGroup(
                    items = listOf(
                        SettingsRowItem(Icons.Outlined.Settings, AppColors.info, "Appearance", "System") {},
                        SettingsRowItem(Icons.Outlined.Settings, AppColors.success, "Connection", "Online", AppColors.success) {}
                    ),
                    cardBg = AppColors.card
                )
                var cardChoice by rememberSaveable { mutableStateOf("system") }
                DsGroupedCard {
                    DsAnchoredChoiceRow("Display mode", listOf(DsSegmentOption("system", "System"), DsSegmentOption("light", "Light"), DsSegmentOption("dark", "Dark")), cardChoice, { cardChoice = it })
                }
                var showActions by rememberSaveable { mutableStateOf(false) }
                TextButton(onClick = { showActions = true }) { Text("Conversation actions") }
                if (showActions) DsActionSheet(onDismiss = { showActions = false }) { dismissThen ->
                    DsActionItem(text = { Text("Rename") }, onClick = dismissThen {})
                    DsActionItem(text = { Text("Delete") }, destructive = true, onClick = dismissThen {})
                }
                DsStatusPill("Connected", AppColors.success)
                var showSheet by rememberSaveable { mutableStateOf(false) }
                TextButton(onClick = { showSheet = true }) { Text("Choose appearance") }
                if (showSheet) {
                    DsBottomSheet(onDismiss = { showSheet = false }) {
                        SettingsRowGroup(
                            items = listOf(
                                SettingsRowItem(Icons.Outlined.Settings, AppColors.info, "Follow system") { showSheet = false }
                            ),
                            cardBg = AppColors.card
                        )
                    }
                }
            }
        }
    }
}
