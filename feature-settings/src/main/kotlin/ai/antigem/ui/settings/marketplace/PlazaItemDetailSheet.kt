package ai.antigem.ui.settings.marketplace

import ai.antigem.core.resources.R
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.designsystem.DsAction
import ai.antigem.ui.designsystem.DsActionGroup
import ai.antigem.ui.designsystem.DsBottomSheet
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsKeyValueCard
import ai.antigem.ui.designsystem.DsKeyValueItem
import ai.antigem.ui.designsystem.DsSheetScrollColumn
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow

internal data class PlazaItemDetailSpec(
    val title: String,
    val subtitle: String,
    val description: String,
    val brandHint: String,
    val fallbackKind: String,
    val logoUrl: String? = null,
    val metadata: List<DsKeyValueItem> = emptyList(),
    val docsUrl: String? = null,
    val primaryLabel: String,
    val primaryBusy: Boolean = false,
    val primaryEnabled: Boolean = true,
    val onPrimaryClick: () -> Unit,
)

/**
 * Adaptive bottom detail sheet for any Shared Extensions plaza item.
 * Consolidates metadata and the external Docs link off the list card per V1 UI standards.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PlazaItemDetailBottomSheet(
    spec: PlazaItemDetailSpec,
    onOpenDocs: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val dedupedMetadata = remember(spec.subtitle, spec.metadata) {
        val subtitleTrimmed = spec.subtitle.trim()
        if (subtitleTrimmed.isEmpty()) {
            spec.metadata
        } else {
            val subtitleTokens = subtitleTrimmed
                .split(" · ")
                .map { it.trim() }
                .filter { it.isNotEmpty() }
            spec.metadata.filterNot { item ->
                val valueTrimmed = item.value.trim()
                valueTrimmed.equals(subtitleTrimmed, ignoreCase = true) ||
                    subtitleTokens.any { token -> token.equals(valueTrimmed, ignoreCase = true) }
            }
        }
    }

    DsBottomSheet(
        onDismiss = onDismiss,
        skipPartiallyExpanded = true
    ) {
        DsSheetScrollColumn(
            contentPadding = PaddingValues(
                horizontal = AgclioDesign.spacing.lg,
                vertical = AgclioDesign.spacing.md
            ),
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)
            ) {
                PlazaBrandIcon(
                    brandHint = spec.brandHint,
                    fallbackKind = spec.fallbackKind,
                    logoUrl = spec.logoUrl,
                    size = AgclioDesign.sizes.touchTarget
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = spec.title,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (spec.subtitle.isNotBlank()) {
                        Text(
                            text = spec.subtitle,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }

            if (spec.description.isNotBlank()) {
                Text(
                    text = spec.description,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            if (dedupedMetadata.isNotEmpty()) {
                DsKeyValueCard(rows = dedupedMetadata)
            }

            val actions = buildList {
                spec.docsUrl?.takeIf { it.isNotBlank() }?.let { url ->
                    add(
                        DsAction(
                            label = stringResource(R.string.ext_plaza_detail_open_docs),
                            onClick = { onOpenDocs(url) },
                            kind = DsButtonKind.SECONDARY
                        )
                    )
                }
                add(
                    DsAction(
                        label = spec.primaryLabel,
                        onClick = spec.onPrimaryClick,
                        kind = DsButtonKind.PRIMARY,
                        loading = spec.primaryBusy,
                        enabled = spec.primaryEnabled && !spec.primaryBusy
                    )
                )
            }
            DsActionGroup(actions = actions)
        }
    }
}
