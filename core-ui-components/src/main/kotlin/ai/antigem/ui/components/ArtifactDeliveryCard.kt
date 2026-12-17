package ai.antigem.ui.components

import ai.antigem.core.resources.R
import ai.antigem.domain.model.StructuredBlock
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.chatContentColors
import ai.antigem.theme.isAppInDarkTheme
import ai.antigem.ui.designsystem.DsCompactRow
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.dsGroupedCardColor
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

private val LocalGroupedArtifactDelivery = staticCompositionLocalOf { false }

/** Cards group visuals only; the caller renders each row with its existing message context. */
@Composable
fun ArtifactDeliveryGroupFrame(
    count: Int,
    content: @Composable () -> Unit,
) {
    ArtifactDeliveryFrame(Modifier) {
        Column {
            Text(
                text = stringResource(R.string.agclio_delivery_files_count, count),
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(
                    horizontal = AgclioDesign.spacing.lg,
                    vertical = AgclioDesign.spacing.sm,
                ),
            )
            DsHairlineDivider()
            CompositionLocalProvider(LocalGroupedArtifactDelivery provides true, content = content)
        }
    }
}

@Composable
private fun ArtifactDeliveryFrame(modifier: Modifier, content: @Composable () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    val isDark = isAppInDarkTheme()
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        color = dsGroupedCardColor(),
        contentColor = scheme.onSurface,
        border = BorderStroke(0.5.dp, scheme.outlineVariant.copy(alpha = if (isDark) 0.28f else 0.36f)),
        shadowElevation = if (isDark) 0.dp else 1.dp,
        content = content,
    )
}

private fun artifactTypeTag(name: String, uri: String): String {
    val ext = name.ifBlank { uri }.substringBefore('#').substringBefore('?')
        .substringAfterLast('.', "").uppercase()
    return when (ext) {
        "ZIP", "TAR", "GZ", "7Z", "RAR" -> "ZIP"
        "APK" -> "APK"
        "PDF" -> "PDF"
        "PATCH", "DIFF" -> "DIFF"
        "MD", "MARKDOWN", "TXT" -> "DOC"
        "PNG", "JPG", "JPEG", "WEBP", "GIF" -> "IMG"
        "XLS", "XLSX", "CSV" -> "XLS"
        else -> ext.takeIf { it.length in 1..4 } ?: "FILE"
    }
}

/**
 * Highlights user-facing deliverable artifacts (shown even in Concise mode).
 */
@Composable
fun ArtifactDeliveryCard(
    block: StructuredBlock.ArtifactDelivery,
    onOpenUri: ((String) -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    val canOpen = block.uri.isNotBlank() && onOpenUri != null
    val links = LocalFileLinkHandler.current
    val grouped = LocalGroupedArtifactDelivery.current
    val row: @Composable () -> Unit = {
        DsCompactRow(
            title = block.name,
            titleColor = if (canOpen) chatContentColors().link else null,
            subtitle = block.summary.ifBlank { block.uri.takeIf { it.isNotBlank() } },
            onClick = { if (canOpen) onOpenUri?.invoke(block.uri) },
            enabled = canOpen,
            leading = {
                val iconTarget = block.uri.ifBlank { block.name }
                val isDark = isAppInDarkTheme()
                val badgeTint = fileTypeIconColor(
                    targetPath = iconTarget,
                    isDir = isDirectoryReference(iconTarget),
                    isDark = isDark,
                    fallback = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .clip(RoundedCornerShape(AgclioDesign.radii.sm))
                        .background(badgeTint.copy(alpha = if (isDark) 0.18f else 0.13f)),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = artifactTypeTag(block.name, block.uri),
                        fontSize = 8.sp,
                        fontWeight = FontWeight.Bold,
                        color = badgeTint,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            },
            trailing = if (canOpen) {
                {
                    val openWith = links.onOpenWith
                    if (openWith != null && (!block.uri.contains("://") || block.uri.startsWith("file://"))) {
                        DsIconButton(
                            icon = DsRoundedIcons.More,
                            label = stringResource(R.string.file_link_handler_open_with),
                            onClick = { openWith(block.uri) }
                        )
                    } else Icon(
                        imageVector = DsRoundedIcons.External,
                        contentDescription = stringResource(R.string.agclio_execution_open_file),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(AgclioDesign.iconSizes.sm)
                    )
                }
            } else null,
            modifier = Modifier.padding(horizontal = AgclioDesign.spacing.xs)
        )
    }
    if (grouped) Box(modifier) { row() } else ArtifactDeliveryFrame(modifier, row)
}
