package ai.antigem.ui.dsh

import ai.antigem.core.resources.R
import ai.antigem.data.agent.dsh.DshChatBackend
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.designsystem.DsBottomSheet
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsObjectRow
import ai.antigem.ui.designsystem.DsSelectionCheck
import ai.antigem.ui.designsystem.DsSheetHeader
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch

/**
 * DSH agent presets live in the shared composer attachment menu: the chat stage keeps one
 * entry per capability, so the preset list opens in an adaptive bottom sheet.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun DshAgentPresetDialog(backend: DshChatBackend, onDismiss: () -> Unit) {
    val presets by backend.agentPresets.collectAsStateWithLifecycle()
    val activePreset by backend.activeAgentPreset.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var selecting by remember { mutableStateOf(false) }

    DsBottomSheet(onDismiss = onDismiss, skipPartiallyExpanded = true) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = AgclioDesign.spacing.lg)
                .padding(bottom = AgclioDesign.spacing.lg),
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
        ) {
            DsSheetHeader(title = stringResource(R.string.agclio_dsh_agent_preset_title))
            if (presets.isEmpty()) {
                DsGroupedCard {
                    Text(
                        text = stringResource(R.string.agclio_dsh_agent_preset_empty),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(AgclioDesign.spacing.md),
                    )
                }
            } else {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState()),
                ) {
                    presets.forEach { preset ->
                        val selected = preset.id == activePreset
                        DsObjectRow(
                            title = backend.agentPresetLabel(preset),
                            subtitle = preset.description.takeIf { it.isNotBlank() },
                            onClick = {
                                if (!selecting) {
                                    selecting = true
                                    scope.launch {
                                        try {
                                            backend.selectAgentPreset(preset.id)
                                            onDismiss()
                                        } finally {
                                            selecting = false
                                        }
                                    }
                                }
                            },
                            enabled = !selecting,
                            trailing = if (selected) {
                                { DsSelectionCheck() }
                            } else {
                                null
                            },
                        )
                    }
                }
            }
        }
    }
}
