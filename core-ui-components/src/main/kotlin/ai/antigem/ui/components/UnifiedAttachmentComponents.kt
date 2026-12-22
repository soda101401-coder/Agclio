package ai.antigem.ui.components

import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.isAppInDarkTheme
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSurfaceRimTier
import ai.antigem.ui.designsystem.dsCardElevationShadow
import ai.antigem.ui.designsystem.dsGroupedCardColor
import ai.antigem.ui.designsystem.dsSurfaceInnerRim
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.util.Locale

/** Attachment appearance only; callers keep their own source, opening and selection policy. */
internal fun attachmentTypeTag(
    name: String,
    uri: String = "",
): String {
    val ext = name.ifBlank { uri }.substringBefore('#').substringBefore('?')
        .substringAfterLast('/').substringAfterLast('\\')
        .substringAfterLast('.', "").uppercase(Locale.ROOT)
    return when (ext) {
        "ZIP", "TAR", "GZ", "TGZ", "7Z", "RAR" -> "ZIP"
        "APK" -> "APK"
        "PDF" -> "PDF"
        "PATCH", "DIFF" -> "DIFF"
        "MD", "MARKDOWN", "TXT" -> "DOC"
        "PNG", "JPG", "JPEG", "WEBP", "GIF", "BMP", "HEIC", "SVG" -> "IMG"
        "XLS", "XLSX", "CSV" -> "XLS"
        "MP4", "MOV", "MKV", "WEBM", "AVI", "M4V" -> "VID"
        "MP3", "WAV", "M4A", "OGG", "OPUS", "FLAC", "AAC" -> "AUD"
        else -> ext.takeIf { it.length in 1..4 } ?: "FILE"
    }
}

@Composable
private fun attachmentBadgeTint(
    name: String,
    uri: String = "",
    isAudio: Boolean = false,
    isVideo: Boolean = false,
    isFolder: Boolean = false,
): Color {
    val isDark = isAppInDarkTheme()
    val scheme = MaterialTheme.colorScheme
    if (isAudio) return if (isDark) Color(0xFFFB923C) else Color(0xFFEA580C)
    if (isVideo) return if (isDark) Color(0xFFC084FC) else Color(0xFF9333EA)
    val target = uri.ifBlank { name }
    return fileTypeIconColor(
        targetPath = target,
        isDir = isFolder || isDirectoryReference(target),
        isDark = isDark,
        fallback = scheme.onSurfaceVariant,
    )
}

@Composable
fun AttachmentTypeBadge(
    name: String,
    uri: String = "",
    isAudio: Boolean = false,
    isVideo: Boolean = false,
    isFolder: Boolean = false,
    size: Dp = 32.dp,
    cornerRadius: Dp = AgclioDesign.radii.sm,
    modifier: Modifier = Modifier,
) {
    val isDark = isAppInDarkTheme()
    val resolvedFolder = isFolder || isDirectoryReference(uri.ifBlank { name })
    val tint = attachmentBadgeTint(
        name = name,
        uri = uri,
        isAudio = isAudio,
        isVideo = isVideo,
        isFolder = resolvedFolder,
    )
    val bgAlpha = if (isDark) 0.18f else 0.13f
    Box(
        modifier = modifier
            .size(size)
            .clip(RoundedCornerShape(cornerRadius))
            .background(tint.copy(alpha = bgAlpha)),
        contentAlignment = Alignment.Center,
    ) {
        when {
            isAudio -> Icon(
                imageVector = DsRoundedIcons.Mic,
                contentDescription = null,
                tint = tint,
                modifier = Modifier.size((size * 0.52f).coerceIn(14.dp, 20.dp)),
            )
            isVideo -> Icon(
                imageVector = DsRoundedIcons.Play,
                contentDescription = null,
                tint = tint,
                modifier = Modifier.size((size * 0.50f).coerceIn(14.dp, 20.dp)),
            )
            resolvedFolder -> Icon(
                imageVector = DsRoundedIcons.Folder,
                contentDescription = null,
                tint = tint,
                modifier = Modifier.size((size * 0.54f).coerceIn(15.dp, 22.dp)),
            )
            else -> Text(
                text = attachmentTypeTag(name, uri),
                fontSize = if (size >= 38.dp) 9.sp else 8.sp,
                fontWeight = FontWeight.Bold,
                color = tint,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
fun Modifier.attachmentThumbnailChrome(cornerRadius: Dp = 10.dp): Modifier {
    val shape = RoundedCornerShape(cornerRadius)
    val scheme = MaterialTheme.colorScheme
    return clip(shape)
        .background(scheme.surfaceContainerHigh)
        .border(0.5.dp, scheme.outlineVariant.copy(alpha = if (isAppInDarkTheme()) 0.40f else 0.46f), shape)
}

@Composable
fun AttachmentCardFrame(
    modifier: Modifier = Modifier,
    cornerRadius: Dp = 20.dp,
    elevated: Boolean = true,
    maxWidth: Dp = Dp.Unspecified,
    content: @Composable () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val isDark = isAppInDarkTheme()
    val sizedModifier = if (maxWidth != Dp.Unspecified) {
        modifier.widthIn(max = maxWidth)
    } else {
        modifier
    }
    val cardShape = RoundedCornerShape(cornerRadius)
    Surface(
        modifier = sizedModifier
            .dsCardElevationShadow(shape = cardShape, isDark = isDark, enabled = elevated)
            .dsSurfaceInnerRim(shape = cardShape, tier = DsSurfaceRimTier.TACTILE),
        shape = cardShape,
        color = dsGroupedCardColor(),
        contentColor = scheme.onSurface,
        shadowElevation = 0.dp,
        content = content,
    )
}
