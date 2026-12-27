package ai.antigem.ui.components

import ai.antigem.core.resources.R
import ai.antigem.domain.model.StructuredBlock
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppColors
import ai.antigem.theme.isAppInDarkTheme
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsInsetDivider
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.dsElasticPress
import android.content.Context
import android.net.Uri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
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
    if (block.requiresWorkspaceVerification || block.nativeAttachment != null) return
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

private enum class VerifiedFileAction { OPEN, SAVE, SHARE }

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
    val keyed = blocks.filter { it.nativeAttachment == null && !it.requiresWorkspaceVerification }.map { it to artifactDownloadKey(it) }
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
                if (keyed.size > 1) {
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
        cornerRadius = AgclioDesign.radii.lg,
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
    modifier: Modifier = Modifier,
    verifiedSize: Long? = null,
    verifiedOwner: Any? = null,
    loadVerifiedFile: (suspend () -> VerifiedDeliveryFile?)? = null,
    onShareVerifiedFile: ((Uri) -> Unit)? = null,
    unavailableLabel: String? = null,
) {
    val isScoped = block.nativeAttachment != null || block.requiresWorkspaceVerification
    if (isScoped && unavailableLabel == null && (loadVerifiedFile == null || verifiedOwner == null)) return
    val target = block.uri.ifBlank { block.name }
    when (if (isScoped) null else artifactMediaKind(block.name, block.uri)) {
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
    val canOpen = unavailableLabel == null && if (isScoped) loadVerifiedFile != null else block.uri.isNotBlank() && onOpenUri != null
    val scope = rememberCoroutineScope()
    var scopedBusy by remember(block, verifiedOwner) { mutableStateOf(false) }
    var scopedSaved by remember(block, verifiedOwner) { mutableStateOf<SavedArtifactDownload?>(null) }
    val grouped = LocalGroupedArtifactDelivery.current
    val receipts by ArtifactDownloadHelper.receipts.collectAsStateWithLifecycle()
    val key = artifactDownloadKey(block)
    val receipt = receipts[key].takeUnless { isScoped }
    val rowState = when {
        scopedBusy -> MediaDownloadState.DOWNLOADING
        scopedSaved != null -> MediaDownloadState.DONE
        else -> receipt?.state ?: MediaDownloadState.IDLE
    }

    fun scopedAction(action: VerifiedFileAction) {
        if (unavailableLabel != null || loadVerifiedFile == null || scopedBusy) return
        scopedBusy = true
        scope.launch {
            try {
                val source = loadVerifiedFile()?.takeIf { it.isCurrent() }
                    ?: throw java.io.IOException("File receipt unavailable")
                if (action == VerifiedFileAction.SAVE) {
                    val saved = source.save(context, block.name)
                        ?: throw java.io.IOException("Failed to publish download")
                    if (source.isCurrent()) {
                        scopedSaved = saved
                        AppToastHelper.showToast(
                            context.getString(R.string.artifact_download_saved, saved.displayName), ChatToastType.SUCCESS,
                        )
                    }
                } else if (source.isCurrent()) {
                    if (action == VerifiedFileAction.SHARE) onShareVerifiedFile?.invoke(source.uri)
                    else ArtifactDownloadHelper.openSavedArtifact(context, scopedSaved ?: SavedArtifactDownload(
                        source.uri, source.mimeType, block.name,
                    ))
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                AppToastHelper.showToast(
                    context.getString(R.string.message_bubble_attachment_unavailable, block.name), ChatToastType.ERROR,
                )
            } finally { scopedBusy = false }
        }
    }

    fun triggerDownload() {
        if (unavailableLabel != null) return
        if (loadVerifiedFile != null) {
            if (rowState == MediaDownloadState.IDLE) scopedAction(VerifiedFileAction.SAVE)
            if (rowState == MediaDownloadState.DONE) scopedAction(VerifiedFileAction.OPEN)
            return
        }
        when (rowState) {
            MediaDownloadState.DONE -> receipt?.saved?.let { ArtifactDownloadHelper.openSavedArtifact(context, it) }
            MediaDownloadState.DOWNLOADING -> Unit
            MediaDownloadState.IDLE -> saveArtifact(context, block, key)
        }
    }

    val isSaved = rowState == MediaDownloadState.DONE
    val subtitle = unavailableLabel ?: if (isSaved) {
        stringResource(R.string.agclio_delivery_saved_open)
    } else {
        attachmentDisplayMeta(
            name = block.name,
            uri = block.uri,
            summary = if (isScoped) "" else block.summary,
            formattedSize = (verifiedSize ?: block.nativeAttachment?.size)?.takeIf { it >= 0L }?.let {
                android.text.format.Formatter.formatShortFileSize(context, it)
            },
        ).let { meta ->
            if (isScoped && block.summary.isNotBlank()) "$meta · ${block.summary}" else meta
        }
    }

    val row: @Composable () -> Unit = {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(enabled = canOpen) {
                    if (isScoped) scopedAction(VerifiedFileAction.OPEN) else onOpenUri?.invoke(block.uri)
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
                    color = if (isSaved && unavailableLabel == null) AppColors.success else scheme.onSurfaceVariant,
                    maxLines = if (unavailableLabel != null) 2 else 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (unavailableLabel == null && isScoped && onShareVerifiedFile != null) {
                DsIconButton(
                    icon = DsRoundedIcons.Share,
                    label = stringResource(R.string.native_share_file, block.name),
                    enabled = !scopedBusy,
                    onClick = { scopedAction(VerifiedFileAction.SHARE) },
                )
            }
            if (unavailableLabel == null) {
                MediaDownloadCircleButton(
                    state = rowState,
                    enabled = if (isScoped) loadVerifiedFile != null else target.isNotBlank(),
                    onClick = ::triggerDownload,
                )
            }
        }
    }

    if (grouped) {
        Box(modifier) { row() }
    } else {
        val cardShape = RoundedCornerShape(AgclioDesign.radii.lg)
        ArtifactDeliveryFrame(
            modifier = modifier.dsElasticPress(enabled = canOpen, highlightShape = cardShape),
            content = row,
        )
    }
}
