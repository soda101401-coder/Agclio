package ai.antigem.ui.components

import ai.antigem.core.resources.R
import ai.antigem.domain.model.StructuredBlock
import ai.antigem.theme.AppColors
import ai.antigem.theme.isAppInDarkTheme
import ai.antigem.ui.designsystem.DsInsetDivider
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.dsElasticPress
import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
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
import androidx.compose.ui.unit.sp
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
    val isDark = isAppInDarkTheme()
    val scheme = MaterialTheme.colorScheme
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
                        start = 14.dp,
                        end = 12.dp,
                        top = 10.dp,
                        bottom = 10.dp,
                    ),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    imageVector = DsRoundedIcons.Folder,
                    contentDescription = null,
                    tint = scheme.onSurfaceVariant.copy(alpha = 0.78f),
                    modifier = Modifier.size(15.dp),
                )
                Text(
                    text = stringResource(R.string.agclio_delivery_files_count, count),
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = scheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.weight(1f))
                if (blocks.size > 1) {
                    val actionTint = if (allDone) AppColors.success else scheme.primary
                    val pillBg = actionTint.copy(alpha = if (isDark) 0.16f else 0.10f)
                    Row(
                        modifier = Modifier
                            .clip(CircleShape)
                            .background(pillBg)
                            .clickable(enabled = !allDone && !anyDownloading) {
                                keyed.forEach { (block, key) ->
                                    if (receipts[key] == null && (block.uri.isNotBlank() || block.name.isNotBlank())) {
                                        saveArtifact(context, block, key)
                                    }
                                }
                            }
                            .padding(horizontal = 10.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Icon(
                            imageVector = if (allDone) DsRoundedIcons.Check else DsRoundedIcons.Download,
                            contentDescription = null,
                            tint = actionTint,
                            modifier = Modifier.size(13.dp),
                        )
                        Text(
                            text = stringResource(
                                if (allDone) R.string.agclio_delivery_all_saved
                                else R.string.agclio_delivery_download_all
                            ),
                            style = MaterialTheme.typography.labelSmall.copy(fontSize = 11.5.sp),
                            fontWeight = FontWeight.SemiBold,
                            color = actionTint,
                            maxLines = 1,
                        )
                    }
                }
            }
            DsInsetDivider(startIndent = 14.dp, endIndent = 14.dp)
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
        cornerRadius = 18.dp,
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
    val scheme = MaterialTheme.colorScheme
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

    val isSaved = rowState == MediaDownloadState.DONE
    val subtitle = if (isSaved) {
        stringResource(R.string.agclio_delivery_saved_open)
    } else {
        attachmentDisplayMeta(
            name = block.name,
            uri = block.uri,
            summary = block.summary,
        )
    }

    val row: @Composable () -> Unit = {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(enabled = canOpen) {
                    if (canOpen) onOpenUri?.invoke(block.uri)
                }
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            AttachmentTypeBadge(
                name = block.name,
                uri = block.uri,
                size = 40.dp,
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = block.name,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = scheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.labelSmall.copy(fontSize = 11.5.sp),
                    fontWeight = if (isSaved) FontWeight.Medium else FontWeight.Normal,
                    color = if (isSaved) AppColors.success else scheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            MediaDownloadCircleButton(
                state = rowState,
                enabled = target.isNotBlank(),
                onClick = ::triggerDownload,
            )
        }
    }

    if (grouped) {
        Box(modifier) { row() }
    } else {
        val cardShape = RoundedCornerShape(18.dp)
        ArtifactDeliveryFrame(
            modifier = modifier.dsElasticPress(enabled = canOpen, highlightShape = cardShape),
            content = row,
        )
    }
}
