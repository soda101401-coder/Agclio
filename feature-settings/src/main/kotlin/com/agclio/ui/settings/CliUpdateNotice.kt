package com.agclio.ui.settings

import com.agclio.core.resources.R
import com.agclio.data.local.SharedTools
import com.agclio.theme.AgclioDesign
import com.agclio.ui.designsystem.DsButton
import com.agclio.ui.designsystem.DsButtonKind
import com.agclio.ui.designsystem.DsGroupedCard
import com.agclio.ui.designsystem.DsHairlineDivider
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource

internal data class CliUpdateNotice(
    val tool: SharedTools.CliToolDescriptor,
    val installed: String,
    val latest: String,
)

internal fun confirmedCliUpdate(
    tool: SharedTools.CliToolDescriptor,
    status: SharedTools.EnvToolStatus?,
    latest: String?,
): CliUpdateNotice? {
    val installed = status?.takeIf { it.installed && it.compatible }?.version ?: return null
    if (latest == null || SharedTools.compareCliVersions(latest, installed)?.let { it > 0 } != true)
        return null
    return CliUpdateNotice(tool, installed, latest)
}

internal fun unseenCliUpdates(
    available: List<CliUpdateNotice>,
    lastShown: Map<String, String>,
): List<CliUpdateNotice> = available.filter { update ->
    val previous = lastShown[update.tool.id]
    previous == null || SharedTools.compareCliVersions(update.latest, previous)?.let { it > 0 } == true
}

@Composable
internal fun CliUpdatesAvailableSheet(
    updates: List<CliUpdateNotice>,
    onDismiss: () -> Unit,
    onReview: () -> Unit,
) {
    SettingsSheet(
        title = stringResource(R.string.cli_updates_available_title),
        onDismiss = onDismiss,
        footer = {
            DsButton(
                text = stringResource(R.string.cli_updates_review),
                modifier = Modifier.fillMaxWidth(),
                kind = DsButtonKind.PRIMARY,
                onClick = onReview,
            )
        },
    ) {
        DsGroupedCard {
            Column {
                updates.forEachIndexed { index, update ->
                    if (index != 0) DsHairlineDivider()
                    Column(
                        Modifier.fillMaxWidth().padding(AgclioDesign.spacing.md),
                        verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xxs),
                    ) {
                        Text(update.tool.title, style = AgclioDesign.typography.rowTitle)
                        Text(
                            stringResource(R.string.cli_updates_version_range, update.installed, update.latest),
                            style = AgclioDesign.typography.rowSubtitle,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
}
