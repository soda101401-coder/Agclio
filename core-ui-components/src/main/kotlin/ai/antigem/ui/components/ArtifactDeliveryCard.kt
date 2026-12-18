package ai.antigem.ui.components

import ai.antigem.core.resources.R
import ai.antigem.domain.model.StructuredBlock
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppColors
import ai.antigem.theme.chatContentColors
import ai.antigem.theme.isAppInDarkTheme
import ai.antigem.ui.designsystem.DsCompactRow
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.dsGroupedCardColor
import android.content.Context
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

private class ArtifactDeliveryDownloadController(
    private val context: Context,
    private val scope: CoroutineScope,
) {
    val states = mutableStateMapOf<String, MediaDownloadState>()
    val savedMap = mutableStateMapOf<String, SavedArtifactDownload>()

    fun stateOf(id: String): MediaDownloadState = states[id] ?: MediaDownloadState.IDLE

    fun trigger(block: StructuredBlock.ArtifactDelivery) {
        val current = stateOf(block.id)
        if (current == MediaDownloadState.DONE) {
            savedMap[block.id]?.let { ArtifactDownloadHelper.openSavedArtifact(context, it) }
            return
        }
        if (current == MediaDownloadState.DOWNLOADING) return
        val source = block.uri.ifBlank { block.name }
        if (source.isBlank()) {
            AppToastHelper.showToast(context.getString(R.string.artifact_download_no_file), ChatToastType.ERROR)
            return
        }
        states[block.id] = MediaDownloadState.DOWNLOADING
        scope.launch {
            val saved = ArtifactDownloadHelper.downloadToPublicDownloads(context, source, block.name)
            if (saved != null) {
                savedMap[block.id] = saved
                states[block.id] = MediaDownloadState.DONE
                AppToastHelper.showToast(
                    context.getString(R.string.artifact_download_saved, saved.displayName),
                    ChatToastType.SUCCESS,
                )
            } else {
                states[block.id] = MediaDownloadState.IDLE
                AppToastHelper.showToast(
                    context.getString(R.string.artifact_download_failed, block.name.ifBlank { source }),
                    ChatToastType.ERROR,
                )
            }
        }
    }

    fun triggerAll(blocks: List<StructuredBlock.ArtifactDelivery>) {
        blocks.forEach { block ->
            if (stateOf(block.id) == MediaDownloadState.IDLE &&
                (block.uri.isNotBlank() || block.name.isNotBlank())
            ) {
                trigger(block)
            }
        }
    }
}

private val LocalGroupedArtifactDelivery = staticCompositionLocalOf { false }
private val LocalArtifactDeliveryDownloads = staticCompositionLocalOf<ArtifactDeliveryDownloadController?> { null }

/** Cards group visuals and batch download state; the caller renders each row with its existing message context. */
@Composable
fun ArtifactDeliveryGroupFrame(
    count: Int,
    blocks: List<StructuredBlock.ArtifactDelivery> = emptyList(),
    content: @Composable () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val blockIds = remember(blocks) { blocks.map { it.id } }
    val controller = remember(context, scope, blockIds) {
        if (blocks.isEmpty()) null else ArtifactDeliveryDownloadController(context, scope)
    }
    val allDone = controller != null && blocks.isNotEmpty() &&
        blocks.all { controller.stateOf(it.id) == MediaDownloadState.DONE }
    val anyDownloading = controller != null &&
        blocks.any { controller.stateOf(it.id) == MediaDownloadState.DOWNLOADING }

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
                if (controller != null && blocks.size > 1) {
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
                                controller.triggerAll(blocks)
                            }
                            .padding(horizontal = 6.dp, vertical = 2.dp),
                    )
                }
            }
            DsHairlineDivider()
            CompositionLocalProvider(
                LocalGroupedArtifactDelivery provides true,
                LocalArtifactDeliveryDownloads provides controller,
                content = content,
            )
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

internal fun artifactTypeTag(name: String, uri: String): String {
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
    val target = block.uri.ifBlank { block.name }
    when {
        isImageMediaPath(block.name, block.uri) -> {
            MarkdownImageView(
                image = MarkdownBlock.Image(alt = block.name, url = target),
                modifier = modifier,
            )
            return
        }
        isVideoMediaPath(block.name, block.uri) -> {
            MarkdownVideoView(
                video = MarkdownBlock.Video(alt = block.name, url = target),
                modifier = modifier,
            )
            return
        }
        isAudioMediaPath(block.name, block.uri) -> {
            MarkdownAudioView(
                audio = MarkdownBlock.Audio(alt = block.name, url = target),
                modifier = modifier,
            )
            return
        }
    }

    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val canOpen = block.uri.isNotBlank() && onOpenUri != null
    val grouped = LocalGroupedArtifactDelivery.current
    val groupController = LocalArtifactDeliveryDownloads.current
    var localState by remember(block.id) { mutableStateOf(MediaDownloadState.IDLE) }
    var localSaved by remember(block.id) { mutableStateOf<SavedArtifactDownload?>(null) }
    val rowState = groupController?.stateOf(block.id) ?: localState

    fun triggerDownload() {
        if (groupController != null) {
            groupController.trigger(block)
            return
        }
        if (localState == MediaDownloadState.DONE) {
            localSaved?.let { ArtifactDownloadHelper.openSavedArtifact(context, it) }
            return
        }
        if (localState == MediaDownloadState.DOWNLOADING) return
        if (target.isBlank()) {
            AppToastHelper.showToast(context.getString(R.string.artifact_download_no_file), ChatToastType.ERROR)
            return
        }
        localState = MediaDownloadState.DOWNLOADING
        scope.launch {
            val saved = ArtifactDownloadHelper.downloadToPublicDownloads(context, target, block.name)
            if (saved != null) {
                localSaved = saved
                localState = MediaDownloadState.DONE
                AppToastHelper.showToast(
                    context.getString(R.string.artifact_download_saved, saved.displayName),
                    ChatToastType.SUCCESS,
                )
            } else {
                localState = MediaDownloadState.IDLE
                AppToastHelper.showToast(
                    context.getString(R.string.artifact_download_failed, block.name.ifBlank { target }),
                    ChatToastType.ERROR,
                )
            }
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
