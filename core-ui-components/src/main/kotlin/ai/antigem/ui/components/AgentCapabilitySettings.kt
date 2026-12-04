package ai.antigem.ui.components

import ai.antigem.data.agent.AgentControl
import ai.antigem.data.agent.AgentControlPlacement
import ai.antigem.data.agent.AgentControlType
import ai.antigem.ui.designsystem.DsAnchoredChoiceRow
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsSegmentOption
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsSwitch
import androidx.compose.runtime.Composable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.key

/** Render advertised settings with the existing design-system controls, without knowing the provider. */
@Composable
fun AgentCapabilitySettings(
    controls: List<AgentControl>,
    onSelect: (String, String) -> Unit,
) {
    val settings = controls.filter { it.placement == AgentControlPlacement.SETTINGS && it.choices.isNotEmpty() }
    if (settings.isEmpty()) return
    DsGroupedCard {
        settings.forEachIndexed { index, control ->
            key(control.id) {
                if (index > 0) DsHairlineDivider()
                val choices = control.choices
                when (control.type) {
                    AgentControlType.TOGGLE -> DsSettingsRow(
                        title = control.label,
                        subtitle = control.description.takeIf { it.isNotBlank() },
                        trailing = {
                            DsSwitch(checked = control.selectedId == "true",
                                enabled = control.selectedId in listOf("true", "false") &&
                                    choices.any { it.id == "true" } && choices.any { it.id == "false" },
                                onCheckedChange = { onSelect(control.id, it.toString()) })
                        }
                    )
                    AgentControlType.SELECT -> Column {
                        DsAnchoredChoiceRow(
                            title = control.label,
                            options = choices.map { DsSegmentOption(value = it.id, label = it.label) },
                            selected = control.selectedId.orEmpty(),
                            onSelect = { value -> if (choices.any { it.id == value }) onSelect(control.id, value) }
                        )
                        val detail = listOfNotNull(
                            control.description.takeIf { it.isNotBlank() },
                            choices.firstOrNull { it.id == control.selectedId }?.description?.takeIf { it.isNotBlank() }
                        ).distinct().joinToString("\n")
                        if (detail.isNotBlank()) Text(detail,
                            modifier = Modifier.padding(horizontal = 12.dp),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
    }
}
