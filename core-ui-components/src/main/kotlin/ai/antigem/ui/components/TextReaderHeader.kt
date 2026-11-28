package ai.antigem.ui.components

import ai.antigem.core.resources.R
import ai.antigem.theme.AntiGemDesign
import ai.antigem.ui.designsystem.DsCircleIconButton
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSegmentOption
import ai.antigem.ui.designsystem.DsSlidingSelector
import ai.antigem.ui.designsystem.DsSlidingSelectorSize
import ai.antigem.ui.designsystem.DsSlidingSelectorStyle
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/** Shared reader chrome only; each host retains its own content, selection and navigation. */
@Composable
fun TextReaderHeader(
    title: String,
    source: Boolean,
    onSourceChange: (Boolean) -> Unit,
    renderedLabel: String,
    copyLabel: String,
    onBack: () -> Unit,
    onCopy: () -> Unit,
    subtitle: String? = null,
    onEdit: (() -> Unit)? = null
) {
    Column {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = AntiGemDesign.spacing.md, vertical = AntiGemDesign.spacing.sm),
            horizontalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.sm),
            verticalAlignment = Alignment.CenterVertically
        ) {
            DsCircleIconButton(DsRoundedIcons.Back, stringResource(R.string.accounts_ui_close), onBack)
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.titleMedium,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (subtitle != null) {
                    Text(subtitle, style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                }
            }
            DsCircleIconButton(DsRoundedIcons.Copy, copyLabel, onCopy)
            if (onEdit != null) {
                DsCircleIconButton(DsRoundedIcons.Edit, stringResource(R.string.file_link_handler_edit_in_ide), onEdit)
            }
        }
        Box(
            Modifier.fillMaxWidth().padding(horizontal = AntiGemDesign.spacing.md, vertical = AntiGemDesign.spacing.sm),
            contentAlignment = Alignment.Center
        ) {
            DsSlidingSelector(
                options = listOf(
                    DsSegmentOption(false, renderedLabel),
                    DsSegmentOption(true, stringResource(R.string.agclio_reader_source))
                ),
                selected = source,
                onSelect = onSourceChange,
                modifier = Modifier.widthIn(max = 180.dp).fillMaxWidth(),
                style = DsSlidingSelectorStyle.HighContrast,
                equalWidth = true,
                size = DsSlidingSelectorSize.Compact
            )
        }
        DsHairlineDivider()
    }
}
