package ai.antigem.ui.components

import ai.antigem.core.resources.R
import ai.antigem.domain.model.StructuredBlock
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppColors
import ai.antigem.theme.chatContentColors
import ai.antigem.ui.designsystem.DsCompactRow
import ai.antigem.ui.designsystem.DsHairlineDivider
import android.content.Context
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle

private fun artifactDownloadKey(block: StructuredBlock.ArtifactDelivery): String =
    ArtifactDownloadHelper.downloadKey("artifact", block.uri.ifBlank { block.name }, block.name)

private fun saveArtifact(context: Context, block: StructuredBlock.ArtifactDelivery, key: String) {
    val source = block.uri.ifBlank { block.name }
    if (source.isBlank()) {
        AppToastHelper.showToast(context.getString(R.string.artifact_download_no_file), ChatToastType.ERROR)
        return
    }
    val title = block.name
    ArtifactDownloadHelper.request(context, "artifact", source, title, key) { app, sourceKey ->
        ArtifactDownloadHelper.downloadToPublicDownloads(app, source, title, sourceKey)
    }
}

private val LocalGroupedArtifactDelivery = staticCompositionLocalOf { false }

/** Cards group visuals and batch download state; the caller renders each row with its existing message context. */
@Composable
fun ArtifactDeliveryGroupFrame(
    count: Int,
    blocks: List<StructuredBlock.ArtifactDelivery> = emptyList(),
    content: @Composable () -> Unit,
) {
    val context = LocalContext.current
    val receipts by ArtifactDownloadHelper.receipts.collectAsStateWithLifecycle()
    val keyed = blocks.map { it to artifactDownloadKey(it) }
    val allDone = keyed.isNotEmpty() && keyed.all { receipts[it.second]?.state == MediaDownloadState.DONE }
    val anyDownloading = keyed.any { receipts[it.second]?.state == MediaDownloadState.DOWNLOADING }

    ArtifactDeliveryFrame(Modifier) {
        Column {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(
                        horizontal = AgclioDesign.spacing.lg,
                        vertical = AgclioDesign.spacing.sm,
                    ),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
            ) {
                Text(
                    text = stringResource(R.string.agclio_delivery_files_count, count),
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.weight(1f))
                if (blocks.size > 1) {
                    Text(
                        text = stringResource(
                            if (allDone) R.string.agclio_delivery_all_saved
                            else R.string.agclio_delivery_download_all
                        ),
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.Medium,
                        color = if (allDone) AppColors.success else MaterialTheme.colorScheme.primary,
                        modifier = Modifier
                            .clip(RoundedCornerShape(AgclioDesign.radii.sm))
                            .clickable(enabled = !allDone && !anyDownloading) {
                                keyed.forEach { (block, key) ->
                                    if (receipts[key] == null && (block.uri.isNotBlank() || block.name.isNotBlank())) {
                                        saveArtifact(context, block, key)
                                    }
                                }
                            }
                            .padding(horizontal = 6.dp, vertical = 2.dp),
                    )
                }
            }
            DsHairlineDivider()
            CompositionLocalProvider(
                LocalGroupedArtifactDelivery provides true,
                content = content,
            )
        }
    }
}

@Composable
private fun ArtifactDeliveryFrame(modifier: Modifier, content: @Composable () -> Unit) {
    AttachmentCardFrame(
        modifier = modifier.fillMaxWidth(),
        cornerRadius = 20.dp,
        elevated = true,
        content = content,
    )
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
    val target = block.uri.ifBlank { block.name }
    when (artifactMediaKind(block.name, block.uri)) {
        ArtifactMediaKind.IMAGE -> {
            MarkdownImageView(
                image = MarkdownBlock.Image(alt = block.name, url = target),
                modifier = modifier,
            )
            return
        }
        ArtifactMediaKind.VIDEO -> {
            MarkdownVideoView(
                video = MarkdownBlock.Video(alt = block.name, url = target),
                modifier = modifier,
            )
            return
        }
        ArtifactMediaKind.AUDIO -> {
            MarkdownAudioView(
                audio = MarkdownBlock.Audio(alt = block.name, url = target),
                modifier = modifier,
            )
            return
        }
        null -> Unit
    }

    val context = LocalContext.current
    val canOpen = block.uri.isNotBlank() && onOpenUri != null
    val grouped = LocalGroupedArtifactDelivery.current
    val receipts by ArtifactDownloadHelper.receipts.collectAsStateWithLifecycle()
    val key = artifactDownloadKey(block)
    val receipt = receipts[key]
    val rowState = receipt?.state ?: MediaDownloadState.IDLE

    fun triggerDownload() {
        when (rowState) {
            MediaDownloadState.DONE -> receipt?.saved?.let { ArtifactDownloadHelper.openSavedArtifact(context, it) }
            MediaDownloadState.DOWNLOADING -> Unit
            MediaDownloadState.IDLE -> saveArtifact(context, block, key)
        }
    }

    val subtitle = if (rowState == MediaDownloadState.DONE) {
        stringResource(R.string.agclio_delivery_saved_open)
    } else {
        block.summary.ifBlank { block.uri.takeIf { it.isNotBlank() } }
    }
    val row: @Composable () -> Unit = {
        DsCompactRow(
            title = block.name,
            titleColor = if (canOpen) chatContentColors().link else null,
            subtitle = subtitle,
            onClick = { if (canOpen) onOpenUri?.invoke(block.uri) },
            enabled = canOpen,
            leading = {
                AttachmentTypeBadge(
                    name = block.name,
                    uri = block.uri,
                    size = 32.dp,
                )
            },
            trailing = {
                MediaDownloadCircleButton(
                    state = rowState,
                    enabled = target.isNotBlank(),
                    onClick = ::triggerDownload,
                )
            },
            modifier = Modifier.padding(horizontal = AgclioDesign.spacing.xs)
        )
    }
    if (grouped) Box(modifier) { row() } else ArtifactDeliveryFrame(modifier, row)
}
