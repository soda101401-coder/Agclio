package ai.antigem.ui.settings.marketplace

import ai.antigem.core.resources.R
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.designsystem.DsAction
import ai.antigem.ui.designsystem.DsActionGroup
import ai.antigem.ui.designsystem.DsBottomSheet
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsKeyValueCard
import ai.antigem.ui.designsystem.DsKeyValueItem
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSheetScrollColumn
import ai.antigem.ui.designsystem.DsStatusPill
import ai.antigem.ui.designsystem.DsStatusTone
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight

internal data class PlazaDetailBadge(
    val label: String,
    val tone: DsStatusTone = DsStatusTone.NEUTRAL,
    val lifecycleDot: Boolean = false
)

internal data class PlazaItemDetailRequest(
    val title: String,
    val subtitle: String = "",
    val description: String = "",
    val badges: List<PlazaDetailBadge> = emptyList(),
    val metadata: List<DsKeyValueItem> = emptyList(),
    val docsUrl: String? = null,
    val secondaryActionLabel: String? = null,
    val secondaryActionIcon: ImageVector? = null,
    val onSecondaryAction: (() -> Unit)? = null,
    val primaryActionLabel: String? = null,
    val primaryActionKind: DsButtonKind = DsButtonKind.PRIMARY,
    val onPrimaryAction: (() -> Unit)? = null
)

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
internal fun PlazaItemDetailBottomSheet(
    request: PlazaItemDetailRequest,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val docsUrl = request.docsUrl?.trim()?.takeIf { it.isNotEmpty() }

    val actions = buildList {
        if (docsUrl != null) {
            add(
                DsAction(
                    label = stringResource(R.string.ext_plaza_detail_view_docs),
                    onClick = { openExternalUrl(context, docsUrl) },
                    kind = DsButtonKind.SECONDARY,
                    leadingIcon = DsRoundedIcons.External
                )
            )
        }
        if (request.secondaryActionLabel != null && request.onSecondaryAction != null) {
            add(
                DsAction(
                    label = request.secondaryActionLabel,
                    onClick = request.onSecondaryAction,
                    kind = DsButtonKind.SECONDARY,
                    leadingIcon = request.secondaryActionIcon
                )
            )
        }
        if (request.primaryActionLabel != null && request.onPrimaryAction != null) {
            add(
                DsAction(
                    label = request.primaryActionLabel,
                    onClick = {
                        onDismiss()
                        request.onPrimaryAction.invoke()
                    },
                    kind = request.primaryActionKind
                )
            )
        }
    }

    DsBottomSheet(onDismiss = onDismiss) {
        DsSheetScrollColumn(
            modifier = Modifier.weight(1f, fill = false),
            contentPadding = PaddingValues(
                horizontal = AgclioDesign.spacing.xl,
                vertical = AgclioDesign.spacing.md
            ),
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs)) {
                Text(
                    text = request.title,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface
                )
                if (request.subtitle.isNotBlank()) {
                    Text(
                        text = request.subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            if (request.badges.isNotEmpty()) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
                    verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs)
                ) {
                    request.badges.forEach { badge ->
                        DsStatusPill(
                            label = badge.label,
                            tone = badge.tone,
                            lifecycleDot = badge.lifecycleDot
                        )
                    }
                }
            }

            if (request.description.isNotBlank()) {
                Text(
                    text = request.description,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            if (request.metadata.isNotEmpty()) {
                DsKeyValueCard(
                    rows = request.metadata,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        }

        if (actions.isNotEmpty()) {
            DsActionGroup(
                actions = actions,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(
                        start = AgclioDesign.spacing.xl,
                        end = AgclioDesign.spacing.xl,
                        top = AgclioDesign.spacing.sm,
                        bottom = AgclioDesign.spacing.lg
                    )
            )
        }
    }
}
