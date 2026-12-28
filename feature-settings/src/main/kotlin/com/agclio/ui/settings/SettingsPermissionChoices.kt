package com.agclio.ui.settings

import com.agclio.ui.designsystem.DsGroupedCard
import com.agclio.ui.designsystem.DsHairlineDivider
import com.agclio.ui.designsystem.DsSelectionCheck
import com.agclio.ui.designsystem.DsSettingsRow
import com.agclio.ui.designsystem.DsStatusTone
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics

internal data class SettingsPermissionChoice(
    val id: String,
    val label: String,
    val description: String,
    val badge: Pair<String, DsStatusTone>? = null
)

@Composable
internal fun SettingsPermissionChoices(
    title: String,
    options: List<SettingsPermissionChoice>,
    selectedKey: String,
    enabled: Boolean,
    onDismiss: () -> Unit,
    onSelect: (String) -> Unit
) {
    SettingsSheet(title = title, onDismiss = onDismiss) {
        DsGroupedCard {
            Column(Modifier.fillMaxWidth().selectableGroup()) {
                options.forEachIndexed { index, option ->
                    if (index > 0) DsHairlineDivider()
                    val current = option.id == selectedKey
                    DsSettingsRow(
                        modifier = Modifier.semantics {
                            role = Role.RadioButton
                            selected = current
                        },
                        title = option.label,
                        subtitle = option.description,
                        subtitleMaxLines = Int.MAX_VALUE,
                        enabled = enabled,
                        onClick = {
                            onDismiss()
                            onSelect(option.id)
                        },
                        trailing = { if (current) DsSelectionCheck() }
                    )
                }
            }
        }
    }
}
