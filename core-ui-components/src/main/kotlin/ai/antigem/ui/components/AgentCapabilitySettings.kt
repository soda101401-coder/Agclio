package ai.antigem.ui.components

import ai.antigem.data.agent.AgentControl
import ai.antigem.data.agent.AgentControlPlacement
import ai.antigem.data.agent.canRenderSwitch
import ai.antigem.ui.designsystem.DsAnchoredChoiceRow
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsMorphingContent
import ai.antigem.ui.designsystem.DsSegmentOption
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsSwitch
import androidx.compose.runtime.Composable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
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
    val context = androidx.compose.ui.platform.LocalContext.current
    val settings = controls.filter { it.placement == AgentControlPlacement.SETTINGS && it.choices.isNotEmpty() }
        .map { AgentControlText.localize(context, it) }
    if (settings.isEmpty()) return
    DsGroupedCard {
        settings.forEachIndexed { index, control ->
            key(control.id) {
                if (index > 0) DsHairlineDivider()
                val choices = control.choices
                val booleanToggle = control.type.canRenderSwitch(control.selectedId, choices.map { it.id })
                if (booleanToggle) DsSettingsRow(
                        title = control.label,
                        subtitle = control.description.takeIf { it.isNotBlank() },
                        trailing = {
                            DsSwitch(checked = control.selectedId == "true",
                                onCheckedChange = { onSelect(control.id, it.toString()) })
                        }
                    )
                else Column {
                        if (choices.size in 2..4) {
                            Column(
                                modifier = Modifier.padding(
                                    horizontal = ai.antigem.theme.AgclioDesign.spacing.lg,
                                    vertical = ai.antigem.theme.AgclioDesign.spacing.md
                                ),
                                verticalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(
                                    ai.antigem.theme.AgclioDesign.spacing.sm
                                )
                            ) {
                                Text(
                                    text = control.label,
                                    style = ai.antigem.theme.AgclioDesign.typography.rowTitle,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                                ai.antigem.ui.designsystem.DsAdaptiveSlidingSelector(
                                    options = choices.map { DsSegmentOption(value = it.id, label = it.displayLabel) },
                                    selected = control.selectedId ?: choices.first().id,
                                    onSelect = { value -> if (choices.any { it.id == value }) onSelect(control.id, value) }
                                )
                            }
                        } else {
                            DsAnchoredChoiceRow(
                                title = control.label,
                                options = choices.map { DsSegmentOption<String?>(value = it.id, label = it.displayLabel) },
                                selected = control.selectedId,
                                onSelect = { value -> if (value != null && choices.any { it.id == value }) onSelect(control.id, value) }
                            )
                        }
                        val detail = listOfNotNull(
                            control.description.takeIf { it.isNotBlank() },
                            choices.firstOrNull { it.id == control.selectedId }?.description?.takeIf { it.isNotBlank() }
                        ).distinct().joinToString("\n")
                        DsMorphingContent(
                            targetState = detail,
                            modifier = Modifier.fillMaxWidth(),
                            label = "agent_capability_detail"
                        ) { text ->
                            if (text.isNotBlank()) {
                                Text(
                                    text,
                                    modifier = Modifier.padding(
                                        start = ai.antigem.theme.AgclioDesign.spacing.lg,
                                        end = ai.antigem.theme.AgclioDesign.spacing.lg,
                                        bottom = ai.antigem.theme.AgclioDesign.spacing.sm
                                    ),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
            }
        }
    }
}
