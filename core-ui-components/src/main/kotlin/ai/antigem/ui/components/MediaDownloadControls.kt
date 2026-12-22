package ai.antigem.ui.components

import ai.antigem.core.resources.R
import ai.antigem.theme.AppColors
import ai.antigem.theme.isAppInDarkTheme
import ai.antigem.ui.designsystem.DsActivityIndicator
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.dsSurfaceInnerRim
import ai.antigem.ui.designsystem.dsElasticPress
import ai.antigem.ui.designsystem.DsSurfaceRimTier
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import java.util.Locale

enum class MediaDownloadState {
    IDLE,
    DOWNLOADING,
    DONE,
}

@Composable
fun MediaDownloadCircleButton(
    state: MediaDownloadState,
    enabled: Boolean,
    onClick: () -> Unit,
    contentDescription: String? = null,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    val isDark = isAppInDarkTheme()
    val backgroundColor = when (state) {
        MediaDownloadState.DOWNLOADING -> scheme.primary.copy(alpha = 0.14f)
        MediaDownloadState.DONE -> AppColors.success.copy(alpha = 0.16f)
        MediaDownloadState.IDLE -> scheme.onSurface.copy(alpha = if (isDark) 0.08f else 0.06f)
    }

    val interactive = enabled && state != MediaDownloadState.DOWNLOADING
    Box(
        modifier = modifier
            .size(36.dp)
            .dsElasticPress(enabled = interactive, highlightShape = CircleShape)
            .clip(CircleShape)
            .background(backgroundColor)
            .dsSurfaceInnerRim(shape = CircleShape, tier = DsSurfaceRimTier.TACTILE, enabled = true)
            .clickable(
                enabled = interactive,
                onClick = onClick,
            ),
        contentAlignment = Alignment.Center,
    ) {
        when (state) {
            MediaDownloadState.DOWNLOADING -> DsActivityIndicator(
                color = scheme.primary,
                diameter = 15.dp,
                delayMillis = 0,
            )
            MediaDownloadState.DONE -> Icon(
                imageVector = DsRoundedIcons.Check,
                contentDescription = contentDescription ?: stringResource(R.string.artifact_download_open),
                tint = AppColors.success,
                modifier = Modifier.size(17.dp),
            )
            MediaDownloadState.IDLE -> Icon(
                imageVector = DsRoundedIcons.Download,
                contentDescription = contentDescription ?: stringResource(R.string.agclio_media_download_action),
                tint = scheme.onSurface,
                modifier = Modifier.size(17.dp),
            )
        }
    }
}

private val IMAGE_MEDIA_EXTENSIONS = setOf(
    "png", "jpg", "jpeg", "webp", "gif", "bmp", "heic", "heif", "avif",
)

private val VIDEO_MEDIA_EXTENSIONS = setOf(
    "mp4", "mov", "webm", "mkv", "m4v", "3gp", "m3u8",
)

private val AUDIO_MEDIA_EXTENSIONS = setOf(
    "mp3", "wav", "m4a", "aac", "ogg", "opus", "flac",
)

private fun extractExtensionFromRaw(raw: String): String {
    val cleaned = raw.trim().substringBefore('#').substringBefore('?')
    if (cleaned.isBlank()) return ""
    val leaf = cleaned.substringAfterLast('/').substringAfterLast('\\')
    val dot = leaf.lastIndexOf('.')
    if (dot <= 0 || dot == leaf.lastIndex) return ""
    return leaf.substring(dot + 1).lowercase(Locale.ROOT)
}

private fun extractMediaExtension(name: String, uri: String): String {
    val primary = name.ifBlank { uri }
    val ext = extractExtensionFromRaw(primary)
    if (ext.isNotEmpty()) return ext
    return if (name.isNotBlank() && uri.isNotBlank()) extractExtensionFromRaw(uri) else ""
}

internal enum class ArtifactMediaKind { IMAGE, VIDEO, AUDIO }

internal fun artifactMediaKind(name: String, uri: String): ArtifactMediaKind? =
    when (extractMediaExtension(name, uri)) {
        in IMAGE_MEDIA_EXTENSIONS -> ArtifactMediaKind.IMAGE
        in VIDEO_MEDIA_EXTENSIONS -> ArtifactMediaKind.VIDEO
        in AUDIO_MEDIA_EXTENSIONS -> ArtifactMediaKind.AUDIO
        else -> null
    }

fun isMediaArtifactPath(name: String, uri: String): Boolean = artifactMediaKind(name, uri) != null
