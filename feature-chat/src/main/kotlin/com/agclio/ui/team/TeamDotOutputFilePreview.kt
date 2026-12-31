package com.agclio.ui.team

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.agclio.theme.isAppInDarkTheme
import com.agclio.ui.components.buildAgclioImageRequest
import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.ui.designsystem.DsSquircleShape
import com.agclio.ui.designsystem.DsSurfaceRimTier
import com.agclio.ui.designsystem.dsFloatingSurfaceChrome
import com.agclio.ui.designsystem.dsGroupedCardColor
import com.agclio.ui.designsystem.dsHighContrastFill
import com.agclio.ui.designsystem.dsOnHighContrastFill
import com.agclio.ui.designsystem.dsSurfaceInnerRim

/**
 * Non-interactive preview of any single output attachment (image, video, audio, or document)
 * used inside [TeamDotFocusedReplyOverlay] so replying to media keeps its exact visual form.
 */
@Composable
internal fun TeamDotOutputFilePreviewBubble(
    file: TeamDotOutputFile,
    bubbleBackground: Color = dsGroupedCardColor(),
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val isDark = isAppInDarkTheme()
    val shape = remember { DsSquircleShape(DOT_ATTACHMENT_BUBBLE_RADIUS) }
    val sizeLabel = remember(file.sizeBytes) { formatDotFileSize(file.sizeBytes) }

    when {
        file.isImage -> {
            Box(
                modifier = modifier
                    .width(DOT_ATTACHMENT_BUBBLE_WIDTH)
                    .clip(shape)
                    .dsSurfaceInnerRim(shape = shape, tier = DsSurfaceRimTier.TACTILE),
            ) {
                AsyncImage(
                    model = buildAgclioImageRequest(context, file.path),
                    contentDescription = file.name,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(156.dp),
                )
            }
        }
        file.isVideo -> {
            Box(
                modifier = modifier
                    .width(DOT_ATTACHMENT_BUBBLE_WIDTH)
                    .height(136.dp)
                    .clip(shape)
                    .background(
                        Brush.linearGradient(
                            colors = listOf(Color(0xFF111827), Color(0xFF1F2937), Color(0xFF2B3444)),
                        ),
                    )
                    .dsSurfaceInnerRim(shape = shape, tier = DsSurfaceRimTier.TACTILE),
                contentAlignment = Alignment.Center,
            ) {
                TeamDotVideoOutputFrame(file, Modifier.fillMaxSize())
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
        file.isAudio -> {
            val barColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.24f)
            val bars = dotAudioFileGlyphBars
            Row(
                modifier = modifier
                    .width(DOT_ATTACHMENT_BUBBLE_WIDTH)
                    .defaultMinSize(minHeight = 56.dp)
                    .clip(shape)
                    .background(bubbleBackground)
                    .dsSurfaceInnerRim(shape = shape, tier = DsSurfaceRimTier.TACTILE)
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
        else -> {
            TeamDotDocumentOutputBubble(
                file = file,
                bubbleBackground = bubbleBackground,
                modifier = modifier,
            )
        }
    }
}
