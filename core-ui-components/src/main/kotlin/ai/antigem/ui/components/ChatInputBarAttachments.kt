package ai.antigem.ui.components

import ai.antigem.core.resources.R
import ai.antigem.domain.model.ChatAttachment
import ai.antigem.theme.AppMotion
import ai.antigem.ui.designsystem.DsActivityIndicator
import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.ui.designsystem.DsProgress
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.dsElasticPress
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage

@Composable
internal fun ChatInputBarAttachmentChip(
    att: ChatAttachment,
    copyProgress: Float?,
    onPreviewImage: (String) -> Unit,
    onOpenPath: (String) -> Unit,
    onOpenLocal: () -> Unit,
    onRemove: () -> Unit,
) {
    val context = LocalContext.current
    val isImg = isImageAttachment(att)
    val removeLabel = stringResource(R.string.browser_screen_remove)
    val imgSource = remember(
        att.id,
        att.localUri,
        att.url,
        att.path,
        att.mimeType,
        isImg,
        att.base64 != null,
        att.base64?.length,
    ) {
        when {
            !att.localUri.isNullOrBlank() -> att.localUri
            !att.url.isNullOrBlank() -> att.url
            att.path.isNotBlank() -> if (att.path.startsWith("file://") || att.path.startsWith("http")) att.path else "file://${att.path}"
            isImg && !att.base64.isNullOrBlank() -> "data:${att.mimeType ?: "image/jpeg"};base64,${att.base64}"
            else -> null
        }
    }

    if (isImg && imgSource != null) {
        val imageRequest = remember(context, imgSource) {
            buildAgclioImageRequest(context, imgSource, crossfade = false)
        }
        val thumbCorner = 14.dp
        Box(
            modifier = Modifier
                .size(54.dp)
                .dsElasticPress(highlightShape = RoundedCornerShape(thumbCorner))
                .attachmentThumbnailChrome(cornerRadius = thumbCorner)
                .clickable { onPreviewImage(imgSource) },
        ) {
            AsyncImage(
                model = imageRequest ?: imgSource,
                contentDescription = att.name,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
            if (copyProgress != null) {
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .background(Color.Black.copy(alpha = 0.56f))
                        .padding(horizontal = 5.dp, vertical = 4.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    if (copyProgress < 0f) {
                        DsActivityIndicator(
                            color = Color.White,
                            diameter = 14.dp,
                            delayMillis = 0,
                        )
                    } else {
                        DsProgress(
                            progress = copyProgress,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(3.dp)
                    .size(18.dp)
                    .clip(CircleShape)
                    .background(Color.Black.copy(alpha = 0.62f))
                    .clickable(
                        role = Role.Button,
                        onClickLabel = removeLabel,
                        onClick = onRemove,
                    ),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = DsRoundedIcons.Close,
                    contentDescription = removeLabel,
                    tint = Color.White,
                    modifier = Modifier.size(11.dp),
                )
            }
        }
        return
    }

    val chipCorner = 14.dp
    val metaText = remember(att.name, att.path, att.size) {
        attachmentDisplayMeta(
            name = att.name,
            uri = att.path,
            formattedSize = if (att.size > 0) ai.antigem.data.files.FileKinds.formatSize(att.size) else null,
        )
    }

    AttachmentCardFrame(
        modifier = Modifier.dsElasticPress(highlightShape = RoundedCornerShape(chipCorner)),
        cornerRadius = chipCorner,
        elevated = false,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(chipCorner))
                    .clickable {
                        when {
                            att.reference && att.path.isNotBlank() -> onOpenPath(att.path)
                            !att.localUri.isNullOrBlank() || !att.base64.isNullOrBlank() -> onOpenLocal()
                            att.path.isNotBlank() -> onOpenPath(att.path)
                            !att.url.isNullOrBlank() -> onOpenPath(att.url.orEmpty())
                            else -> AppToastHelper.showToast(
                                context.getString(R.string.message_bubble_attachment_unavailable, att.name),
                                ChatToastType.ERROR,
                            )
                        }
                    }
                    .padding(start = 7.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                AttachmentTypeBadge(
                    name = att.name,
                    uri = att.path,
                    isAudio = att.isAudio,
                    size = 34.dp,
                )
                Spacer(modifier = Modifier.width(8.dp))
                Column(modifier = Modifier.widthIn(max = 138.dp)) {
                    Text(
                        text = att.name,
                        fontSize = 12.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (copyProgress != null) {
                        if (copyProgress < 0f) {
                            DsLoadingRow(
                                label = stringResource(R.string.incoming_share_dialog_saving),
                                modifier = Modifier.widthIn(max = 124.dp),
                            )
                        } else {
                            Text(
                                text = stringResource(R.string.chat_input_bar_copying, ((copyProgress * 100).toInt()).toString()),
                                fontSize = 10.5.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                            )
                            DsProgress(
                                progress = copyProgress,
                                modifier = Modifier.width(110.dp).padding(top = 2.dp),
                            )
                        }
                    } else if (metaText.isNotBlank()) {
                        Text(
                            text = metaText,
                            fontSize = 10.5.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.width(2.dp))
            Box(
                modifier = Modifier
                    .padding(end = 6.dp)
                    .size(22.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f))
                    .clickable(
                        role = Role.Button,
                        onClickLabel = removeLabel,
                        onClick = onRemove,
                    ),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = DsRoundedIcons.Close,
                    contentDescription = removeLabel,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(12.dp),
                )
            }
        }
    }
}

// The dock height anchors both the jump button and the timeline. Keep measuring
// the actual slot (including large fonts) but never place an invisible control.
@Composable
internal fun Modifier.workspaceCapsuleMotion(visible: Boolean, reducedMotion: Boolean): Modifier {
    val target = if (visible) 1f else 0f
    val fade = animateFloatAsState(
        target, AppMotion.standardTween(AppMotion.Durations.FAST, reducedMotion),
        label = "workspace_capsule_fade"
    )
    val progress = animateFloatAsState(
        target, AppMotion.Springs.snappy(reducedMotion), label = "workspace_capsule_motion"
    )
    val painted = remember(fade) { derivedStateOf { fade.value > 0f } }
    val slot = if (visible) this else clearAndSetSemantics {}.focusProperties { canFocus = false }
    return slot.layout { measurable, constraints ->
        val capsule = measurable.measure(constraints)
        layout(capsule.width, capsule.height) {
            if (painted.value) {
                capsule.placeRelativeWithLayer(0, 0) {
                    alpha = fade.value
                    transformOrigin = TransformOrigin(0f, 1f)
                    val hidden = 1f - progress.value
                    scaleX = 1f - 0.16f * hidden
                    scaleY = scaleX
                    translationY = (capsule.height / 3) * hidden
                }
            }
        }
    }
}

/** An attachment shown and sent as a picture; an image sent only by path (too big to shrink, TIFF, …) counts as a file. */
internal fun isImageAttachment(att: ChatAttachment): Boolean =
    !(att.reference && att.base64.isNullOrBlank()) && (
        att.isImage || att.name.endsWith(".jpg", true) || att.name.endsWith(".png", true) ||
            att.name.endsWith(".jpeg", true) || att.name.endsWith(".webp", true) ||
            att.name.endsWith(".gif", true) || att.mimeType?.startsWith("image/") == true
        )
