package com.agclio.ui.components

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.material3.LocalContentColor
import com.agclio.theme.isAppInDarkTheme
import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.ui.designsystem.DsSurfaceRimTier
import com.agclio.ui.designsystem.dsFloatingControlElevation
import com.agclio.ui.designsystem.dsGroupedCardColor
import com.agclio.ui.designsystem.dsSurfaceInnerRim
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.lerp as lerpColor
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineHeightStyle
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

/**
 * Clean human-readable resource subtitle that never dumps raw `file://` or deep container paths
 * into user-facing artifact cards.
 */
internal fun attachmentDisplayMeta(
    name: String,
    uri: String = "",
    summary: String = "",
    formattedSize: String? = null,
): String {
    val cleanSummary = summary.trim()
    if (cleanSummary.isNotEmpty()) return cleanSummary
    val tag = attachmentTypeTag(name, uri)
    val parts = buildList {
        if (tag.isNotBlank()) add(tag)
        if (!formattedSize.isNullOrBlank()) add(formattedSize.trim())
    }
    return parts.joinToString(" · ").ifBlank { tag }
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

/**
 * Sculpted iOS-style file-sheet & media resource emblem:
 * - Audio / Video / Folder: layered vertical-gradient squircle with crisp top-edge specular rim
 *   and centered rounded vector icon.
 * - Documents / Code / Diff / Archive / PDF: folded-corner document sheet drawn in vector Canvas
 *   with a subtle paper gradient, dog-ear crease, and anchored high-contrast semantic extension ribbon.
 */
@Composable
fun AttachmentTypeBadge(
    name: String,
    uri: String = "",
    isAudio: Boolean = false,
    isVideo: Boolean = false,
    isFolder: Boolean = false,
    size: Dp = 36.dp,
    cornerRadius: Dp = 10.dp,
    modifier: Modifier = Modifier,
) {
    val isDark = isAppInDarkTheme()
    val scheme = MaterialTheme.colorScheme
    val resolvedFolder = isFolder || isDirectoryReference(uri.ifBlank { name })
    val tint = attachmentBadgeTint(
        name = name,
        uri = uri,
        isAudio = isAudio,
        isVideo = isVideo,
        isFolder = resolvedFolder,
    )

    if (isAudio || isVideo || resolvedFolder || size < 30.dp) {
        val shape = RoundedCornerShape(cornerRadius)
        val topFill = lerpColor(tint, Color.White, if (isDark) 0.14f else 0.24f)
            .copy(alpha = if (isDark) 0.24f else 0.18f)
        val bottomFill = tint.copy(alpha = if (isDark) 0.15f else 0.11f)
        val borderTint = tint.copy(alpha = if (isDark) 0.30f else 0.24f)
        Box(
            modifier = modifier
                .size(size)
                .clip(shape)
                .background(Brush.verticalGradient(listOf(topFill, bottomFill)))
                .border(0.75.dp, borderTint, shape),
            contentAlignment = Alignment.Center,
        ) {
            when {
                isAudio -> Icon(
                    imageVector = DsRoundedIcons.Mic,
                    contentDescription = null,
                    tint = tint,
                    modifier = Modifier.size((size * 0.50f).coerceIn(14.dp, 22.dp)),
                )
                isVideo -> Icon(
                    imageVector = DsRoundedIcons.Play,
                    contentDescription = null,
                    tint = tint,
                    modifier = Modifier.size((size * 0.48f).coerceIn(14.dp, 22.dp)),
                )
                resolvedFolder -> Icon(
                    imageVector = DsRoundedIcons.Folder,
                    contentDescription = null,
                    tint = tint,
                    modifier = Modifier.size((size * 0.52f).coerceIn(15.dp, 24.dp)),
                )
                else -> Text(
                    text = attachmentTypeTag(name, uri),
                    style = TextStyle(
                        fontSize = 8.sp,
                        lineHeight = 8.sp,
                        fontWeight = FontWeight.Bold,
                        letterSpacing = 0.2.sp,
                        color = tint,
                        platformStyle = PlatformTextStyle(includeFontPadding = false),
                        lineHeightStyle = LineHeightStyle(
                            alignment = LineHeightStyle.Alignment.Center,
                            trim = LineHeightStyle.Trim.Both,
                        ),
                    ),
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        return
    }

    // Sculpted folded-corner document sheet + anchored semantic extension pill
    val tag = attachmentTypeTag(name, uri)
    val sheetTop = if (isDark) {
        lerpColor(scheme.surfaceContainerHighest, tint, 0.12f)
    } else {
        Color.White
    }
    val sheetBottom = if (isDark) {
        lerpColor(scheme.surfaceContainerHigh, tint, 0.18f)
    } else {
        lerpColor(Color(0xFFF7F8FA), tint, 0.10f)
    }
    val sheetStroke = if (isDark) {
        lerpColor(Color.White.copy(alpha = 0.16f), tint.copy(alpha = 0.34f), 0.45f)
    } else {
        lerpColor(Color.Black.copy(alpha = 0.09f), tint.copy(alpha = 0.28f), 0.45f)
    }
    val foldFill = if (isDark) {
        tint.copy(alpha = 0.24f)
    } else {
        tint.copy(alpha = 0.16f)
    }
    val lineColor = if (isDark) {
        Color.White.copy(alpha = 0.16f)
    } else {
        Color.Black.copy(alpha = 0.10f)
    }
    val ribbonFill = if (isDark) {
        lerpColor(tint, Color.Black, 0.14f).copy(alpha = 0.92f)
    } else {
        tint.copy(alpha = 0.94f)
    }
    val ribbonHeight = size * 0.33f
    val ribbonInset = size * 0.04f
    val ribbonBottomGap = size * 0.13f
    val ribbonShape = RoundedCornerShape(ribbonHeight * 0.34f)
    val labelFontSize = with(LocalDensity.current) { (ribbonHeight * 0.62f).toSp() }

    Box(
        modifier = modifier.size(size),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val w = this.size.width
            val h = this.size.height
            val padX = w * 0.11f
            val padY = h * 0.05f
            val left = padX
            val right = w - padX
            val top = padY
            val bottom = h - padY
            val r = w * 0.14f
            val fold = w * 0.24f

            val sheetPath = Path().apply {
                moveTo(left + r, top)
                lineTo(right - fold, top)
                lineTo(right, top + fold)
                lineTo(right, bottom - r)
                quadraticTo(right, bottom, right - r, bottom)
                lineTo(left + r, bottom)
                quadraticTo(left, bottom, left, bottom - r)
                lineTo(left, top + r)
                quadraticTo(left, top, left + r, top)
                close()
            }
            drawPath(
                path = sheetPath,
                brush = Brush.verticalGradient(
                    colors = listOf(sheetTop, sheetBottom),
                    startY = top,
                    endY = bottom,
                ),
            )

            // Dog-ear folded corner flap
            val foldPath = Path().apply {
                moveTo(right - fold, top)
                lineTo(right - fold, top + fold - r * 0.35f)
                quadraticTo(right - fold, top + fold, right - fold + r * 0.35f, top + fold)
                lineTo(right, top + fold)
                close()
            }
            drawPath(path = foldPath, color = foldFill)

            // Subtle document micro-lines above the extension ribbon
            val lineStart = left + w * 0.13f
            val lineStroke = (w * 0.045f).coerceAtLeast(1.dp.toPx())
            val y1 = top + h * 0.28f
            val y2 = top + h * 0.41f
            drawLine(
                color = lineColor,
                start = Offset(lineStart, y1),
                end = Offset(right - fold - w * 0.04f, y1),
                strokeWidth = lineStroke,
                cap = StrokeCap.Round,
            )
            drawLine(
                color = lineColor,
                start = Offset(lineStart, y2),
                end = Offset(right - w * 0.16f, y2),
                strokeWidth = lineStroke,
                cap = StrokeCap.Round,
            )

            // Outer crisp hairline around the document sheet
            drawPath(
                path = sheetPath,
                color = sheetStroke,
                style = Stroke(
                    width = 0.85.dp.toPx(),
                    join = StrokeJoin.Round,
                ),
            )
        }

        // Anchored semantic extension ribbon & centered label share the same container
        // so glyph alignment stays dead-center across all icon sizes and system font scales.
        Box(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .padding(start = ribbonInset, end = ribbonInset, bottom = ribbonBottomGap)
                .height(ribbonHeight)
                .clip(ribbonShape)
                .background(ribbonFill),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = tag,
                style = TextStyle(
                    fontSize = labelFontSize,
                    lineHeight = labelFontSize,
                    fontWeight = FontWeight.ExtraBold,
                    letterSpacing = 0.3.sp,
                    color = Color.White,
                    platformStyle = PlatformTextStyle(includeFontPadding = false),
                    lineHeightStyle = LineHeightStyle(
                        alignment = LineHeightStyle.Alignment.Center,
                        trim = LineHeightStyle.Trim.Both,
                    ),
                ),
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Clip,
            )
        }
    }
}

@Composable
fun Modifier.attachmentThumbnailChrome(cornerRadius: Dp = 12.dp): Modifier {
    val shape = RoundedCornerShape(cornerRadius)
    val scheme = MaterialTheme.colorScheme
    return clip(shape)
        .background(scheme.surfaceContainerHigh)
        .border(0.6.dp, scheme.outlineVariant.copy(alpha = if (isAppInDarkTheme()) 0.38f else 0.44f), shape)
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
    CompositionLocalProvider(LocalContentColor provides scheme.onSurface) {
        Box(
            modifier = sizedModifier
                .then(
                    if (elevated) {
                        Modifier.dsFloatingControlElevation(shape = cardShape, isDark = isDark)
                    } else {
                        Modifier
                    }
                )
                .clip(cardShape)
                .background(dsGroupedCardColor(), cardShape)
                .dsSurfaceInnerRim(shape = cardShape, tier = DsSurfaceRimTier.TACTILE),
        ) {
            content()
        }
    }
}
