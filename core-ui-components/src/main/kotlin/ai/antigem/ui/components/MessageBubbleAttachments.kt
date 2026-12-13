package ai.antigem.ui.components

import ai.antigem.core.resources.R
import ai.antigem.data.remote.HubMediaResolver
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.chatContentColors
import ai.antigem.ui.designsystem.DsRoundedIcons
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
private fun UserMessageImageItem(
    attachment: ai.antigem.domain.model.ChatAttachment,
    modifier: Modifier = Modifier,
    onImageClick: (String) -> Unit
) {
    val context = LocalContext.current
    val rawUri: String = remember(attachment) {
        val path = attachment.path
        val localUri = attachment.localUri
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
    val memKey = remember(rawUri) { HubMediaResolver.normalizeKey(rawUri) }
    var resolvedUri by remember(rawUri) {
        mutableStateOf(if (rawUri.isNotBlank()) HubMediaResolver.getResolvedUriSync(context, rawUri) else "")
    }

    LaunchedEffect(rawUri) {
        if (rawUri.isNotBlank() && !HubMediaResolver.isLocalOrCached(context, rawUri)) {
            val res = HubMediaResolver.resolveMediaUri(context, rawUri)
            if (res.isNotBlank()) {
                resolvedUri = res
            }
        }
    }

    // a bridge file needs the authenticated fetch above; Coil alone would be refused
    val finalUri = resolvedUri.ifBlank { if (HubMediaResolver.isBridgeFileUrl(rawUri)) "" else rawUri }
    val cachedBytes = remember(memKey) { HubMediaResolver.getImageBytes(memKey) }
    val base64Payload = remember(cachedBytes, finalUri, attachment.base64) {
        when {
            cachedBytes != null -> null
            finalUri.startsWith("data:image/") -> finalUri.substringAfter("base64,")
            !attachment.base64.isNullOrBlank() -> attachment.base64
            else -> null
        }
    }
    var decodeFailed by remember(base64Payload) { mutableStateOf(false) }
    val decodedEntry by produceState<Pair<String, ByteArray>?>(null, base64Payload) {
        value = null
        decodeFailed = false
        if (base64Payload.isNullOrBlank()) return@produceState
        val bytes = withContext(Dispatchers.Default) {
            try {
                android.util.Base64.decode(base64Payload, android.util.Base64.DEFAULT)
            } catch (_: Exception) {
                null
            }
        }
        if (bytes != null) {
            value = base64Payload to bytes
        } else {
            decodeFailed = true
        }
    }
    val decodedBytes = decodedEntry?.takeIf { it.first === base64Payload }?.second
    val coilData: Any? = when {
        cachedBytes != null -> cachedBytes
        base64Payload != null -> decodedBytes ?: if (decodeFailed && finalUri.isNotBlank()) finalUri else null
        finalUri.isNotBlank() -> finalUri
        else -> null
    }

    val thumbShape = RoundedCornerShape(16.dp)
    Box(
        modifier = modifier
            .clip(thumbShape)
            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
            .border(0.5.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f), thumbShape)
            .clickable {
                when {
                    finalUri.isNotBlank() -> onImageClick(finalUri)
                    // image kept only as data (e.g. a reopened Claude chat)
                    !attachment.base64.isNullOrBlank() -> onImageClick("data:${attachment.mimeType ?: "image/jpeg"};base64,${attachment.base64}")
                }
            },
        contentAlignment = Alignment.Center
    ) {
        if (coilData != null) {
            AsyncImage(
                model = coil.request.ImageRequest.Builder(context)
                    .data(coilData)
                    .memoryCacheKey(memKey.ifBlank { null })
                    .crossfade(false)
                    .listener(
                        onSuccess = { _, _ -> android.util.Log.d("ANTI_MEDIA", "AsyncImage: Loaded successfully for ${attachment.name}") },
                        onError = { _, res -> android.util.Log.e("ANTI_MEDIA", "AsyncImage: Failed for ${attachment.name}: ${res.throwable.message}") }
                    )
                    .build(),
                contentDescription = attachment.name,
                contentScale = ContentScale.Crop,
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

@Composable
internal fun UserMessageDocumentItem(
    attachment: ai.antigem.domain.model.ChatAttachment
) {
    val context = LocalContext.current
    val fileLinkHandler = LocalFileLinkHandler.current
    val scope = rememberCoroutineScope()

    val isText = remember(attachment) {
        val mime = attachment.mimeType?.lowercase() ?: ""
        val ext = (attachment.name.ifBlank { attachment.path }).substringAfterLast('.', "").lowercase()
        mime.startsWith("text/") || mime.contains("json") || mime.contains("javascript") ||
                mime.contains("xml") || mime.contains("yaml") || mime.contains("toml") ||
                mime.contains("markdown") || ext in listOf(
            "txt", "md", "markdown", "kt", "kts", "java", "py", "js", "ts", "jsx", "tsx",
            "html", "css", "json", "xml", "yaml", "yml", "toml", "sh", "bash", "c", "cpp",
            "h", "hpp", "rs", "go", "sql", "gradle", "properties", "conf", "ini", "log", "env"
        )
    }

    Surface(
        shape = RoundedCornerShape(AgclioDesign.radii.md),
        color = MaterialTheme.colorScheme.background.copy(alpha = 0.55f),
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(AgclioDesign.radii.md))
            .clickable {
                if (attachment.reference && attachment.path.isNotBlank()) {
                    // a file on the agent's machine (sent by path): opened like any file link (encoded, the handler decodes)
                    fileLinkHandler.onOpenFile(java.net.URLEncoder.encode(attachment.path, "UTF-8"))
                    return@clickable
                }
                if (!attachment.localUri.isNullOrBlank() || !attachment.base64.isNullOrBlank()) {
                    scope.launch {
                        openChatLocalAttachment(context, attachment)
                    }
                    return@clickable
                }
                val bridgeUrl = attachment.url?.takeIf { HubMediaResolver.isBridgeFileUrl(it) }
                if (bridgeUrl != null && attachment.localUri.isNullOrBlank()) {
                    // saved on the bridge (Claude chat): fetch it, then open like a local file
                    scope.launch {
                        val file = HubMediaResolver.downloadBridgeFile(context, bridgeUrl, attachment.name)
                        if (file == null) {
                            AppToastHelper.showToast(context.getString(R.string.message_bubble_attachment_unavailable, attachment.name), ChatToastType.ERROR)
                        } else if (isText) {
                            fileLinkHandler.onOpenFile(file.absolutePath)
                        } else {
                            try {
                                val uri = androidx.core.content.FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
                                val intent = Intent(Intent.ACTION_VIEW).apply {
                                    setDataAndType(uri, attachment.mimeType ?: "*/*")
                                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                }
                                context.startActivity(Intent.createChooser(intent, attachment.name))
                            } catch (e: Exception) {
                                AppToastHelper.showToast(context.getString(R.string.message_bubble_cannot_open, e.message.orEmpty()), ChatToastType.ERROR)
                            }
                        }
                    }
                    return@clickable
                }
                if (isText) {
                    val targetPath = when {
                        attachment.path.isNotBlank() -> attachment.path
                        !attachment.localUri.isNullOrBlank() -> attachment.localUri.orEmpty()
                        else -> ""
                    }
                    if (targetPath.isNotBlank()) fileLinkHandler.onOpenFile(targetPath)
                    else AppToastHelper.showToast(context.getString(R.string.message_bubble_attachment_unavailable, attachment.name), ChatToastType.ERROR)
                } else {
                    try {
                        val uri = when {
                            !attachment.localUri.isNullOrBlank() -> Uri.parse(attachment.localUri)
                            attachment.path.isNotBlank() && File(attachment.path).exists() -> {
                                val file = File(attachment.path)
                                androidx.core.content.FileProvider.getUriForFile(
                                    context,
                                    "${context.packageName}.fileprovider",
                                    file
                                )
                            }
                            else -> null
                        }
                        if (uri != null) {
                            val intent = Intent(Intent.ACTION_VIEW).apply {
                                setDataAndType(uri, attachment.mimeType ?: "*/*")
                                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                            }
                            context.startActivity(Intent.createChooser(intent, attachment.name))
                        } else {
                            AppToastHelper.showToast(context.getString(R.string.message_bubble_attachment_unavailable, attachment.name), ChatToastType.ERROR)
                        }
                    } catch (e: Exception) {
                        AppToastHelper.showToast(context.getString(R.string.message_bubble_cannot_open, e.message.orEmpty()), ChatToastType.ERROR)
                    }
                }
            }
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = DsRoundedIcons.File,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(24.dp)
            )
            Spacer(modifier = Modifier.width(8.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = attachment.name,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = chatContentColors().link,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (attachment.size > 0L) {
                    val sizeKb = attachment.size / 1024.0
                    val sizeStr = if (sizeKb >= 1024) String.format("%.1f MB", sizeKb / 1024.0) else String.format("%.0f KB", sizeKb)
                    Text(
                        text = sizeStr,
                        fontSize = 11.sp,
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
                    )
                }
            }
        }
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
