package com.agclio.ui.team

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.agclio.theme.isAppInDarkTheme
import com.agclio.ui.components.buildAgclioImageRequest
import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.ui.designsystem.DsSquircleShape
import com.agclio.ui.designsystem.DsSurfaceRimTier
import com.agclio.ui.designsystem.dsElasticPress
import com.agclio.ui.designsystem.dsFloatingSurfaceChrome
import com.agclio.ui.designsystem.dsGroupedCardColor
import com.agclio.ui.designsystem.dsHighContrastFill
import com.agclio.ui.designsystem.dsOnHighContrastFill
import com.agclio.ui.designsystem.dsSurfaceInnerRim
import java.util.Locale

internal val DOT_ATTACHMENT_BUBBLE_WIDTH = 252.dp
internal val DOT_ATTACHMENT_BUBBLE_RADIUS = 18.dp
private val DOT_ATTACHMENT_GAP = 6.dp
private val DOT_GALLERY_TILE_GAP = 2.5.dp
/** Decorative audio file glyph, not a claim about amplitude or a measured waveform. */
internal val dotAudioFileGlyphBars = listOf(5f, 8f, 12f, 7f, 14f, 10f, 6f, 11f, 15f, 8f,
    13f, 6f, 10f, 14f, 8f, 11f, 7f, 13f, 9f, 5f)

/**
 * Apple-standard Dot output file and media delivery stack:
 * - Unified 252dp attachment width across images, video, audio, and documents.
 * - Symmetric 18dp continuous squircle corners on all four sides (never squared off on the leading edge).
 * - Grounded bubbles use surface-ladder fills + TACTILE inner rim + M01 elastic press (zero blur, zero ripple).
 * - Long-press opens M05 anchored fluid menu (Open / Save / Share / Reply).
 */
@Composable
internal fun TeamDotOutputFileBubbles(
    files: List<TeamDotOutputFile>,
    bubbleBackground: Color = dsGroupedCardColor(),
    onOpen: (TeamDotOutputFile) -> Unit,
    onSave: (TeamDotOutputFile) -> Unit,
    onShare: (TeamDotOutputFile) -> Unit,
    onReplyFile: ((TeamDotOutputFile) -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    if (files.isEmpty()) return
    val images = remember(files) { files.filter { it.isImage } }
    val videos = remember(files) { files.filter { it.isVideo } }
    val audios = remember(files) { files.filter { it.isAudio } }
    val docs = remember(files) { files.filter { !it.isImage && !it.isVideo && !it.isAudio } }

    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(DOT_ATTACHMENT_GAP),
    ) {
        if (images.isNotEmpty()) {
            TeamDotImageGalleryBubble(
                images = images,
                onOpen = onOpen,
                onSave = onSave,
                onShare = onShare,
                onReplyFile = onReplyFile,
            )
        }
        videos.forEach { file ->
            TeamDotVideoOutputBubble(
                file = file,
                onOpen = onOpen,
                onSave = onSave,
                onShare = onShare,
                onReplyFile = onReplyFile,
            )
        }
        audios.forEach { file ->
            TeamDotAudioOutputBubble(
                file = file,
                bubbleBackground = bubbleBackground,
                onOpen = onOpen,
                onSave = onSave,
                onShare = onShare,
                onReplyFile = onReplyFile,
            )
        }
        docs.forEach { file ->
            TeamDotDocumentOutputBubble(
                file = file,
                bubbleBackground = bubbleBackground,
                onOpen = onOpen,
                onSave = onSave,
                onShare = onShare,
                onReplyFile = onReplyFile,
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun TeamDotImageGalleryBubble(
    images: List<TeamDotOutputFile>,
    onOpen: (TeamDotOutputFile) -> Unit,
    onSave: (TeamDotOutputFile) -> Unit,
    onShare: (TeamDotOutputFile) -> Unit,
    onReplyFile: ((TeamDotOutputFile) -> Unit)?,
) {
    val context = LocalContext.current
    val outerShape = remember { DsSquircleShape(DOT_ATTACHMENT_BUBBLE_RADIUS) }
    val rows = remember(images) { images.chunked(2) }

    Box(
        modifier = Modifier
            .width(DOT_ATTACHMENT_BUBBLE_WIDTH)
            .clip(outerShape)
            .dsSurfaceInnerRim(shape = outerShape, tier = DsSurfaceRimTier.TACTILE),
    ) {
        if (images.size == 1) {
            val file = images.first()
            TeamDotOutputFileMenu(
                file = file,
                onOpen = onOpen,
                onSave = onSave,
                onShare = onShare,
                onReply = onReplyFile,
            ) { onLongPress ->
                AsyncImage(
                    model = buildAgclioImageRequest(context, file.path),
                    contentDescription = file.name,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(156.dp)
                        .dsElasticPress(highlightShape = outerShape)
                        .combinedClickable(
                            interactionSource = remember(file.path) { MutableInteractionSource() },
                            indication = null,
                            onClick = { onOpen(file) },
                            onLongClick = onLongPress,
                        ),
                )
            }
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(DOT_GALLERY_TILE_GAP)) {
                rows.forEach { rowFiles ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(DOT_GALLERY_TILE_GAP),
                    ) {
                        rowFiles.forEach { file ->
                            Box(modifier = Modifier.weight(1f)) {
                                TeamDotOutputFileMenu(
                                    file = file,
                                    onOpen = onOpen,
                                    onSave = onSave,
                                    onShare = onShare,
                                    onReply = onReplyFile,
                                ) { onLongPress ->
                                    AsyncImage(
                                        model = buildAgclioImageRequest(context, file.path),
                                        contentDescription = file.name,
                                        contentScale = ContentScale.Crop,
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .height(118.dp)
                                            .dsElasticPress()
                                            .combinedClickable(
                                                interactionSource = remember(file.path) { MutableInteractionSource() },
                                                indication = null,
                                                onClick = { onOpen(file) },
                                                onLongClick = onLongPress,
                                            ),
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun TeamDotVideoOutputBubble(
    file: TeamDotOutputFile,
    onOpen: (TeamDotOutputFile) -> Unit,
    onSave: (TeamDotOutputFile) -> Unit,
    onShare: (TeamDotOutputFile) -> Unit,
    onReplyFile: ((TeamDotOutputFile) -> Unit)?,
) {
    val isDark = isAppInDarkTheme()
    val shape = remember { DsSquircleShape(DOT_ATTACHMENT_BUBBLE_RADIUS) }
    val sizeLabel = remember(file.sizeBytes) { formatDotFileSize(file.sizeBytes) }

    TeamDotOutputFileMenu(
        file = file,
        onOpen = onOpen,
        onSave = onSave,
        onShare = onShare,
        onReply = onReplyFile,
    ) { onLongPress ->
        Box(
            modifier = Modifier
                .width(DOT_ATTACHMENT_BUBBLE_WIDTH)
                .height(136.dp)
                .dsElasticPress(highlightShape = shape)
                .clip(shape)
                .background(
                    Brush.linearGradient(
                        colors = listOf(Color(0xFF111827), Color(0xFF1F2937), Color(0xFF2B3444)),
                    ),
                )
                .dsSurfaceInnerRim(shape = shape, tier = DsSurfaceRimTier.TACTILE)
                .combinedClickable(
                    interactionSource = remember(file.path) { MutableInteractionSource() },
                    indication = null,
                    onClick = { onOpen(file) },
                    onLongClick = onLongPress,
                ),
            contentAlignment = Alignment.Center,
        ) {
            TeamDotVideoOutputFrame(file, Modifier.fillMaxSize())
            // Floating frosted play control (valid floating overlay surface)
            Box(
                modifier = Modifier
                    .size(42.dp)
                    .dsFloatingSurfaceChrome(
                        shape = CircleShape,
                        isDark = isDark,
                        backdropBase = Color(0x8810141C),
                    ),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = DsRoundedIcons.Play,
                    contentDescription = file.name,
                    tint = Color.White,
                    modifier = Modifier.size(18.dp),
                )
            }
            if (sizeLabel.isNotBlank()) {
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(end = 10.dp, bottom = 9.dp)
                        .clip(CircleShape)
                        .background(Color.Black.copy(alpha = 0.48f))
                        .padding(horizontal = 7.dp, vertical = 2.dp),
                ) {
                    Text(
                        text = sizeLabel,
                        style = MaterialTheme.typography.labelSmall.copy(
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                        ),
                        color = Color.White.copy(alpha = 0.94f),
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun TeamDotAudioOutputBubble(
    file: TeamDotOutputFile,
    bubbleBackground: Color,
    onOpen: (TeamDotOutputFile) -> Unit,
    onSave: (TeamDotOutputFile) -> Unit,
    onShare: (TeamDotOutputFile) -> Unit,
    onReplyFile: ((TeamDotOutputFile) -> Unit)?,
) {
    val shape = remember { DsSquircleShape(DOT_ATTACHMENT_BUBBLE_RADIUS) }
    val sizeLabel = remember(file.sizeBytes) { formatDotFileSize(file.sizeBytes) }
    val barColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.24f)
    val bars = dotAudioFileGlyphBars

    TeamDotOutputFileMenu(
        file = file,
        onOpen = onOpen,
        onSave = onSave,
        onShare = onShare,
        onReply = onReplyFile,
    ) { onLongPress ->
        Row(
            modifier = Modifier
                .width(DOT_ATTACHMENT_BUBBLE_WIDTH)
                .defaultMinSize(minHeight = 56.dp)
                .dsElasticPress(highlightShape = shape)
                .clip(shape)
                .background(bubbleBackground)
                .dsSurfaceInnerRim(shape = shape, tier = DsSurfaceRimTier.TACTILE)
                .combinedClickable(
                    interactionSource = remember(file.path) { MutableInteractionSource() },
                    indication = null,
                    onClick = { onOpen(file) },
                    onLongClick = onLongPress,
                )
                .padding(start = 11.dp, end = 14.dp, top = 10.dp, bottom = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(11.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(34.dp)
                    .clip(CircleShape)
                    .background(dsHighContrastFill()),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = DsRoundedIcons.Play,
                    contentDescription = file.name,
                    tint = dsOnHighContrastFill(),
                    modifier = Modifier.size(15.dp),
                )
            }
            Canvas(
                modifier = Modifier
                    .weight(1f)
                    .height(18.dp),
            ) {
                val count = bars.size
                val barW = 2.5.dp.toPx()
                val step = if (count > 1) (size.width - barW) / (count - 1) else 0f
                val maxH = size.height
                bars.forEachIndexed { idx, hDp ->
                    val h = (hDp.dp.toPx()).coerceAtMost(maxH)
                    val x = idx * step
                    val y = (maxH - h) / 2f
                    drawRoundRect(
                        color = barColor,
                        topLeft = Offset(x, y),
                        size = Size(barW, h),
                        cornerRadius = CornerRadius(barW / 2f, barW / 2f),
                    )
                }
            }
            if (sizeLabel.isNotBlank()) {
                Text(
                    text = sizeLabel,
                    style = MaterialTheme.typography.labelSmall.copy(
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                    ),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                )
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun TeamDotDocumentOutputBubble(
    file: TeamDotOutputFile,
    bubbleBackground: Color = dsGroupedCardColor(),
    onOpen: ((TeamDotOutputFile) -> Unit)? = null,
    onSave: ((TeamDotOutputFile) -> Unit)? = null,
    onShare: ((TeamDotOutputFile) -> Unit)? = null,
    onReplyFile: ((TeamDotOutputFile) -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val shape = remember { DsSquircleShape(DOT_ATTACHMENT_BUBBLE_RADIUS) }
    val sizeText = remember(file.sizeBytes) { formatDotFileSize(file.sizeBytes) }
    val interactive = onOpen != null

    val bubbleContent: @Composable (onLongPress: (() -> Unit)?) -> Unit = { onLongPress ->
        Row(
            modifier = modifier
                .width(DOT_ATTACHMENT_BUBBLE_WIDTH)
                .defaultMinSize(minHeight = 56.dp)
                .dsElasticPress(enabled = interactive, highlightShape = shape)
                .clip(shape)
                .background(bubbleBackground)
                .dsSurfaceInnerRim(shape = shape, tier = DsSurfaceRimTier.TACTILE)
                .then(
                    if (interactive) {
                        Modifier.combinedClickable(
                            interactionSource = remember(file.path) { MutableInteractionSource() },
                            indication = null,
                            onClick = { onOpen?.invoke(file) },
                            onLongClick = onLongPress,
                        )
                    } else {
                        Modifier
                    },
                )
                .padding(start = 11.dp, end = 14.dp, top = 9.dp, bottom = 9.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(11.dp),
        ) {
            TeamDotFoldedDocumentIcon(extension = file.extension)
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = file.name,
                    style = MaterialTheme.typography.bodyMedium.copy(
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Medium,
                    ),
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (sizeText.isNotBlank()) {
                    Text(
                        text = sizeText,
                        style = MaterialTheme.typography.labelSmall.copy(fontSize = 12.sp),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }

    if (onOpen != null && onSave != null && onShare != null) {
        TeamDotOutputFileMenu(
            file = file,
            onOpen = onOpen,
            onSave = onSave,
            onShare = onShare,
            onReply = onReplyFile,
        ) { onLongPress ->
            bubbleContent(onLongPress)
        }
    } else {
        bubbleContent(null)
    }
}

private data class DotBadgeStyle(
    val label: String,
    val color: Color,
)

private fun resolveDotBadgeStyle(extension: String, isDark: Boolean): DotBadgeStyle {
    val ext = extension.trim().lowercase(Locale.ROOT)
    return when (ext) {
        "doc", "docx" -> DotBadgeStyle(ext.uppercase(Locale.ROOT), Color(0xFF185ABD))
        "xls", "xlsx", "csv" -> DotBadgeStyle(ext.uppercase(Locale.ROOT), Color(0xFF107C41))
        "ppt", "pptx" -> DotBadgeStyle(ext.uppercase(Locale.ROOT), Color(0xFFC43E1C))
        "pdf" -> DotBadgeStyle("PDF", if (isDark) Color(0xFFC62828) else Color(0xFFB80000))
        "html", "htm" -> DotBadgeStyle("HTML", Color(0xFFD94A1E))
        "patch", "diff" -> DotBadgeStyle("DIFF", if (isDark) Color(0xFF5B5BD6) else Color(0xFF4F46E5))
        "kt", "kts", "java", "py", "js", "ts", "tsx", "jsx", "json", "yaml", "yml", "xml", "rs", "go", "sh", "sql", "c", "cpp" ->
            DotBadgeStyle(ext.uppercase(Locale.ROOT).take(4), if (isDark) Color(0xFF5B5BD6) else Color(0xFF4F46E5))
        "zip", "tar", "gz", "tgz", "7z", "rar", "jar" ->
            DotBadgeStyle(ext.uppercase(Locale.ROOT).take(4), if (isDark) Color(0xFFB45309) else Color(0xFFA16207))
        "apk" -> DotBadgeStyle("APK", Color(0xFF15803D))
        "" -> DotBadgeStyle("FILE", if (isDark) Color(0xFF525866) else Color(0xFF475060))
        else -> DotBadgeStyle(ext.uppercase(Locale.ROOT).take(4), if (isDark) Color(0xFF525866) else Color(0xFF475060))
    }
}

/**
 * Modern surface-ladder folded-corner document icon with an overhanging official-brand corner badge.
 * - Dark mode: luminous translucent paper step (15% -> 7% white gradient + 18% hairline rim).
 * - Light mode: silky platinum paper (#F7F8FB -> #ECEFF5 + 9% slate rim) on pure-white bubbles.
 */
@Composable
internal fun TeamDotFoldedDocumentIcon(
    extension: String,
    modifier: Modifier = Modifier,
) {
    val isDark = isAppInDarkTheme()
    val badge = remember(extension, isDark) { resolveDotBadgeStyle(extension, isDark) }
    val paperTop = if (isDark) Color.White.copy(alpha = 0.15f) else Color(0xFFF7F8FB)
    val paperBottom = if (isDark) Color.White.copy(alpha = 0.07f) else Color(0xFFECEFF5)
    val paperStroke = if (isDark) Color.White.copy(alpha = 0.18f) else Color(0xFF0F172A).copy(alpha = 0.09f)
    val foldColor = if (isDark) Color.White.copy(alpha = 0.22f) else Color(0xFFDCE1EB)
    val motifColor = if (isDark) Color.White.copy(alpha = 0.26f) else Color(0xFF0F172A).copy(alpha = 0.16f)
    val badgeShape = remember { RoundedCornerShape(5.dp) }

    Box(
        modifier = modifier.size(width = 40.dp, height = 38.dp),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(
            modifier = Modifier
                .size(width = 32.dp, height = 36.dp)
                .offset(x = 3.dp),
        ) {
            val w = size.width
            val h = size.height
            val sx = w / 32f
            val sy = h / 36f
            val r = 5f * sx
            val pad = 1f * sx
            val foldX = 20.2f * sx
            val foldY = 11.8f * sy

            val sheetPath = Path().apply {
                moveTo(pad + r, pad)
                lineTo(foldX, pad)
                lineTo(w - pad, foldY)
                lineTo(w - pad, h - pad - r)
                quadraticTo(w - pad, h - pad, w - pad - r, h - pad)
                lineTo(pad + r, h - pad)
                quadraticTo(pad, h - pad, pad, h - pad - r)
                lineTo(pad, pad + r)
                quadraticTo(pad, pad, pad + r, pad)
                close()
            }

            // Base surface-ladder vertical fill
            drawPath(
                path = sheetPath,
                brush = Brush.verticalGradient(colors = listOf(paperTop, paperBottom)),
            )

            // Subtle ambient tint radiating from the lower-left badge
            drawPath(
                path = sheetPath,
                brush = Brush.radialGradient(
                    colors = listOf(badge.color.copy(alpha = 0.14f), Color.Transparent),
                    center = Offset(w * 0.15f, h * 0.85f),
                    radius = w * 0.95f,
                ),
            )

            // Specular rim stroke
            drawPath(
                path = sheetPath,
                color = paperStroke,
                style = Stroke(width = 0.9.dp.toPx()),
            )

            // Minimalist 2-line top-left document motif
            drawLine(
                color = motifColor,
                start = Offset(7f * sx, 9.5f * sy),
                end = Offset(15.5f * sx, 9.5f * sy),
                strokeWidth = 1.6.dp.toPx(),
                cap = StrokeCap.Round,
            )
            drawLine(
                color = motifColor,
                start = Offset(7f * sx, 13.5f * sy),
                end = Offset(21.5f * sx, 13.5f * sy),
                strokeWidth = 1.6.dp.toPx(),
                cap = StrokeCap.Round,
            )

            // Dog-ear fold flap
            val foldCorner = 3f * sx
            val foldPath = Path().apply {
                moveTo(foldX, pad)
                lineTo(foldX, foldY - foldCorner)
                quadraticTo(foldX, foldY, foldX + foldCorner, foldY)
                lineTo(w - pad, foldY)
                close()
            }
            drawPath(path = foldPath, color = foldColor)
        }

        // Overhanging official-brand corner badge
        Box(
            modifier = Modifier
                .align(Alignment.BottomStart)
                .padding(bottom = 4.dp)
                .widthIn(min = 26.dp)
                .height(15.dp)
                .clip(badgeShape)
                .background(badge.color)
                .padding(horizontal = 4.5.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = badge.label,
                color = Color.White,
                fontSize = 7.5.sp,
                fontWeight = FontWeight.ExtraBold,
                letterSpacing = 0.35.sp,
                lineHeight = 8.sp,
                maxLines = 1,
                softWrap = false,
            )
        }
    }
}

/** Use the same bounded native frame cache as chat video playback, not an image decoder for MP4. */
@Composable
internal fun TeamDotVideoOutputFrame(file: TeamDotOutputFile, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val key = com.agclio.data.remote.HubMediaResolver.stableDiskCacheKey(file.path) +
        ":dot-file:${file.sizeBytes}"
    androidx.compose.runtime.key(key) {
        val preview by androidx.compose.runtime.produceState(
            com.agclio.ui.components.VideoThumbnailCache.peek(key), key,
        ) {
            try {
                val stream = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    com.agclio.data.remote.HubMediaResolver.mediaStreamFor(file.path)
                }
                value = com.agclio.ui.components.VideoThumbnailCache.load(context.applicationContext, key, stream)
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // No confirmed frame; leave the file's generic video affordance.
                value = null
            }
        }
        preview?.bitmap?.let { bitmap ->
            androidx.compose.foundation.Image(
                bitmap = remember(bitmap) { bitmap.asImageBitmap() },
                contentDescription = file.name,
                contentScale = ContentScale.Crop,
                modifier = modifier,
            )
        }
    }
}
