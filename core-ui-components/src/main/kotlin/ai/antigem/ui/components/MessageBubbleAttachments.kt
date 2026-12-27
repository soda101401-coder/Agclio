package ai.antigem.ui.components

import ai.antigem.core.resources.R
import ai.antigem.data.remote.HubMediaResolver
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.designsystem.DsRoundedIcons
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.ExperimentalFoundationApi
import ai.antigem.ui.designsystem.dsElasticPress
import ai.antigem.ui.designsystem.DsInsetDivider
import android.content.Context
import android.content.Intent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import kotlinx.coroutines.launch

/** Logical resource opens are injected by the focused chat host. */
val LocalRustAttachmentPreview = staticCompositionLocalOf<(suspend (ai.antigem.domain.model.ChatAttachment) -> ai.antigem.domain.model.ChatAttachment?)?> { null }

@Composable
private fun UserMessageImageItem(
    attachment: ai.antigem.domain.model.ChatAttachment,
    modifier: Modifier = Modifier,
    onImageClick: (String) -> Unit
) {
    val context = LocalContext.current
    val rustPreview = LocalRustAttachmentPreview.current
    var resolvedRustUri by remember(attachment.id, attachment.rustResourceId) { mutableStateOf<String?>(null) }
    LaunchedEffect(attachment.id, attachment.rustResourceId, attachment.localUri, attachment.url, attachment.path, attachment.base64) {
        val hasDirect = !attachment.localUri.isNullOrBlank() || !attachment.url.isNullOrBlank() ||
            attachment.path.isNotBlank() || !attachment.base64.isNullOrBlank()
        if (!hasDirect && !attachment.rustResourceId.isNullOrBlank() && resolvedRustUri.isNullOrBlank()) {
            resolvedRustUri = rustPreview?.invoke(attachment)?.localUri?.takeIf(String::isNotBlank)
        }
    }
    val rawUri: String = remember(attachment.id, attachment.localUri, resolvedRustUri, attachment.url, attachment.path) {
        val path = attachment.path
        val localUri = attachment.localUri ?: resolvedRustUri
        val attUrl = attachment.url
        when {
            !localUri.isNullOrBlank() -> localUri
            !attUrl.isNullOrBlank() -> ai.antigem.data.preferences.AuthPreferences.rebaseBridgeUrl(attUrl)
            path.startsWith("data:image/") || path.startsWith("http://") || path.startsWith("https://") || path.startsWith("content://") -> path
            path.startsWith("file://") -> path
            path.isNotBlank() -> "file://$path"
            else -> ""
        }
    }
    // Reopened chats can carry both a stale path and an embedded preview.
    var useEmbedded by remember(attachment.id, rawUri) { mutableStateOf(rawUri.isBlank()) }
    val canonicalSource = remember(rawUri, attachment.id, attachment.mimeType, attachment.base64 != null, attachment.base64?.length, useEmbedded) {
        val payload = attachment.base64
        if (useEmbedded && !payload.isNullOrBlank()) {
            val mime = attachment.mimeType?.takeIf { it.startsWith("image/", true) } ?: "image/jpeg"
            "data:$mime;base64,$payload"
        } else rawUri
    }
    val imageRequest = remember(context, canonicalSource) {
        buildAgclioImageRequest(context, canonicalSource, crossfade = false)
    }

    Box(
        modifier = modifier
            .attachmentThumbnailChrome(cornerRadius = 16.dp)
            .clickable(enabled = canonicalSource.isNotBlank()) {
                onImageClick(canonicalSource)
            },
        contentAlignment = Alignment.Center
    ) {
        if (imageRequest != null) {
            AsyncImage(
                model = imageRequest,
                contentDescription = attachment.name,
                contentScale = ContentScale.Crop,
                onError = {
                    if (!attachment.base64.isNullOrBlank() && !rawUri.startsWith("data:", true)) {
                        useEmbedded = true
                    }
                },
                modifier = Modifier.fillMaxSize()
            )
        } else {
            Icon(
                imageVector = DsRoundedIcons.Image,
                contentDescription = attachment.name,
                tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.55f),
                modifier = Modifier.size(26.dp)
            )
        }
    }
}

@Composable
internal fun UserMessageImagesGrid(
    attachments: List<ai.antigem.domain.model.ChatAttachment>,
    onImageClick: (String) -> Unit,
    alignment: Alignment.Horizontal = Alignment.End
) {
    if (attachments.isEmpty()) return

    val thumbSize = 88.dp
    val chunks = remember(attachments) { attachments.chunked(3) }
    Column(
        horizontalAlignment = alignment,
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        for (row in chunks) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                for (att in row) {
                    UserMessageImageItem(
                        attachment = att,
                        modifier = Modifier.size(thumbSize),
                        onImageClick = onImageClick
                    )
                }
            }
        }
    }
}

private fun isTextDocumentAttachment(attachment: ai.antigem.domain.model.ChatAttachment): Boolean {
    val mime = attachment.mimeType?.lowercase() ?: ""
    val ext = (attachment.name.ifBlank { attachment.path }).substringAfterLast('.', "").lowercase()
    return mime.startsWith("text/") || mime.contains("json") || mime.contains("javascript") ||
        mime.contains("xml") || mime.contains("yaml") || mime.contains("toml") ||
        mime.contains("markdown") || ext in listOf(
            "txt", "md", "markdown", "patch", "diff", "kt", "kts", "java", "py", "js", "ts", "jsx", "tsx",
            "html", "css", "json", "xml", "yaml", "yml", "toml", "sh", "bash", "c", "cpp",
            "h", "hpp", "rs", "go", "sql", "gradle", "properties", "conf", "ini", "log", "env"
        )
}

private fun formatAttachmentSize(sizeBytes: Long): String? {
    if (sizeBytes <= 0L) return null
    val sizeKb = sizeBytes / 1024.0
    return if (sizeKb >= 1024) String.format("%.1f MB", sizeKb / 1024.0) else String.format("%.0f KB", sizeKb)
}

@Composable
private fun UserMessageDocumentRow(
    attachment: ai.antigem.domain.model.ChatAttachment,
    onLongClick: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val fileLinkHandler = LocalFileLinkHandler.current
    val scope = rememberCoroutineScope()
    val isText = remember(attachment.id, attachment.mimeType, attachment.name, attachment.path) { isTextDocumentAttachment(attachment) }
    val displayName = attachment.name.ifBlank {
        attachment.path.substringAfterLast('/').ifBlank { "Attachment" }
    }
    val subtitle = remember(attachment.size) { formatAttachmentSize(attachment.size) }
    val iconTarget = attachment.path.ifBlank { attachment.url.orEmpty().ifBlank { displayName } }
    val rustPreview = LocalRustAttachmentPreview.current
    var opening by remember(attachment) { mutableStateOf(false) }

    fun openAttachment() {
        if (attachment.rustResourceId != null) {
            if (opening) return
            opening = true
            scope.launch {
                try {
                    val local = rustPreview?.invoke(attachment)
                    if (local == null) {
                        AppToastHelper.showToast(context.getString(R.string.message_bubble_attachment_unavailable, displayName), ChatToastType.ERROR)
                    } else openChatLocalAttachment(context, local)
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    AppToastHelper.showToast(context.getString(R.string.message_bubble_attachment_unavailable, displayName), ChatToastType.ERROR)
                } finally { opening = false }
            }
            return
        }
        if (attachment.reference && attachment.path.isNotBlank()) {
            // a file on the agent's machine (sent by path): opened like any file link (encoded, the handler decodes)
            fileLinkHandler.openAttachmentPath(attachment.path)
            return
        }
        if (!attachment.localUri.isNullOrBlank() || !attachment.base64.isNullOrBlank()) {
            scope.launch {
                openChatLocalAttachment(context, attachment)
            }
            return
        }
        val bridgeUrl = attachment.url?.takeIf { HubMediaResolver.isBridgeFileUrl(it) }
        if (bridgeUrl != null && attachment.localUri.isNullOrBlank()) {
            // saved on the bridge (Claude chat): fetch it, then open like a local file
            scope.launch {
                val file = HubMediaResolver.downloadBridgeFile(context, bridgeUrl, attachment.name)
                if (file == null) {
                    AppToastHelper.showToast(context.getString(R.string.message_bubble_attachment_unavailable, displayName), ChatToastType.ERROR)
                } else if (isText && !ai.antigem.data.preferences.AuthPreferences.isRemoteEndpoint()) {
                    fileLinkHandler.openAttachmentPath(file.absolutePath)
                } else {
                    try {
                        val uri = androidx.core.content.FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
                        val intent = Intent(Intent.ACTION_VIEW).apply {
                            setDataAndType(uri, attachment.mimeType ?: "*/*")
                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        }
                        context.startActivity(Intent.createChooser(intent, displayName))
                    } catch (e: Exception) {
                        AppToastHelper.showToast(context.getString(R.string.message_bubble_cannot_open, e.message.orEmpty()), ChatToastType.ERROR)
                    }
                }
            }
            return
        }
        // A path-only binary has the same runtime ownership as a source link.
        if (attachment.path.isNotBlank()) {
            fileLinkHandler.openAttachmentPath(attachment.path)
        } else {
            AppToastHelper.showToast(context.getString(R.string.message_bubble_attachment_unavailable, displayName), ChatToastType.ERROR)
        }
    }

    val metaLine = remember(displayName, iconTarget, subtitle) {
        attachmentDisplayMeta(name = displayName, uri = iconTarget, formattedSize = subtitle)
    }
    @OptIn(ExperimentalFoundationApi::class)
    Row(
        modifier = modifier
            .fillMaxWidth()
            .combinedClickable(
                onClick = ::openAttachment,
                onLongClick = onLongClick,
            )
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        AttachmentTypeBadge(
            name = displayName,
            uri = iconTarget,
            size = 38.dp,
        )
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = displayName,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = metaLine,
                style = MaterialTheme.typography.labelSmall.copy(fontSize = 11.5.sp),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Icon(
            imageVector = DsRoundedIcons.Right,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.50f),
            modifier = Modifier.size(AgclioDesign.iconSizes.sm),
        )
    }
}

/** Unified user-sent file card matching ArtifactDeliveryCard's surface, border, and semantic file badge. */
@Composable
fun UserMessageDocumentsCard(
    attachments: List<ai.antigem.domain.model.ChatAttachment>,
    onLongClick: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    if (attachments.isEmpty()) return
    val cardShape = RoundedCornerShape(18.dp)
    AttachmentCardFrame(
        modifier = modifier.dsElasticPress(enabled = attachments.size == 1, highlightShape = cardShape),
        cornerRadius = 18.dp,
        maxWidth = 310.dp,
    ) {
        Column {
            if (attachments.size > 1) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 14.dp, end = 12.dp, top = 10.dp, bottom = 9.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(
                        imageVector = DsRoundedIcons.Folder,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.78f),
                        modifier = Modifier.size(15.dp),
                    )
                    Text(
                        text = stringResource(R.string.agclio_delivery_files_count, attachments.size),
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                DsInsetDivider(startIndent = 14.dp, endIndent = 14.dp)
            }
            attachments.forEachIndexed { index, doc ->
                if (index > 0) {
                    DsInsetDivider(startIndent = 62.dp, endIndent = 12.dp)
                }
                UserMessageDocumentRow(
                    attachment = doc,
                    onLongClick = onLongClick,
                )
            }
        }
    }
}

@Composable
internal fun UserMessageDocumentItem(
    attachment: ai.antigem.domain.model.ChatAttachment,
    onLongClick: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    AttachmentCardFrame(
        modifier = modifier.fillMaxWidth(),
        cornerRadius = AgclioDesign.radii.md,
        elevated = false,
    ) {
        UserMessageDocumentRow(
            attachment = attachment,
            onLongClick = onLongClick,
        )
    }
}


/** Shared draft/history preview for phone-owned attachments. Never route their URI through a guest runtime. */
internal suspend fun openChatLocalAttachment(context: Context, attachment: ai.antigem.domain.model.ChatAttachment) {
    try {
        val uri = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            ai.antigem.data.files.AttachedFiles.previewUri(context, attachment)
        } ?: error(context.getString(R.string.message_bubble_attachment_unavailable, attachment.name))
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, context.contentResolver.getType(uri) ?: attachment.mimeType ?: "*/*")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(Intent.createChooser(intent, attachment.name))
    } catch (cancelled: kotlinx.coroutines.CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        AppToastHelper.showToast(context.getString(R.string.message_bubble_cannot_open, failure.message.orEmpty()), ChatToastType.ERROR)
    }
}
