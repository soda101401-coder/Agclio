package ai.antigem.ui.components

import ai.antigem.core.resources.R
import ai.antigem.domain.model.ChatAttachment
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppMotion
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsProgress
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.notifications.AppToastHelper
import ai.antigem.ui.notifications.ChatToastType
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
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
    val imgSource = remember(att) {
        when {
            !att.localUri.isNullOrBlank() -> att.localUri
            !att.url.isNullOrBlank() -> att.url
            att.path.isNotBlank() -> if (att.path.startsWith("file://") || att.path.startsWith("http")) att.path else "file://${att.path}"
            isImg && !att.base64.isNullOrBlank() -> "data:${att.mimeType ?: "image/jpeg"};base64,${att.base64}"
            else -> null
        }
    }

    AttachmentCardFrame(cornerRadius = AgclioDesign.radii.md, elevated = false) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(AgclioDesign.radii.md))
                    .clickable {
                        when {
                            isImg && imgSource != null -> onPreviewImage(imgSource)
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
                    .padding(start = 5.dp, end = 2.dp, top = 4.dp, bottom = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (isImg && imgSource != null) {
                    Box(
                        modifier = Modifier
                            .size(36.dp)
                            .attachmentThumbnailChrome(),
                    ) {
                        AsyncImage(
                            model = imgSource,
                            contentDescription = att.name,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                } else {
                    AttachmentTypeBadge(
                        name = att.name,
                        uri = att.path,
                        isAudio = att.isAudio,
                        size = 28.dp,
                    )
                }
                Spacer(modifier = Modifier.width(6.dp))
                Column(modifier = Modifier.widthIn(max = 130.dp)) {
                    Text(
                        text = att.name,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (copyProgress != null) {
                        if (copyProgress < 0f) {
                            ai.antigem.ui.designsystem.DsLoadingRow(
                                label = stringResource(R.string.incoming_share_dialog_saving),
                                modifier = Modifier.widthIn(max = 120.dp),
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
                    } else if (att.reference && att.size > 0) {
                        Text(
                            text = ai.antigem.data.files.FileKinds.formatSize(att.size),
                            fontSize = 10.5.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.width(2.dp))
            DsIconButton(
                icon = DsRoundedIcons.Close,
                label = stringResource(R.string.browser_screen_remove),
                onClick = onRemove,
                modifier = Modifier.size(24.dp).padding(end = 4.dp),
                tint = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f),
                iconSize = 13.dp,
            )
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
