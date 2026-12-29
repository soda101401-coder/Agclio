package com.agclio.ui.video

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import com.agclio.core.video.CaptionBackground
import com.agclio.core.video.CaptionBackgroundStyle
import com.agclio.core.video.CaptionBitmapOverlay
import com.agclio.core.video.CaptionEvent
import com.agclio.core.video.CaptionPreset
import com.agclio.core.video.CaptionStyleConfig
import com.agclio.core.video.KeyframeInterpolator
import com.agclio.core.video.OverlayItem
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import com.agclio.core.video.OverlayKind
import com.agclio.core.video.OverlayPosition
import com.agclio.core.video.VideoStickerLibrary
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import com.agclio.theme.AgclioDesign
import com.agclio.ui.designsystem.DsSquircleShape

@Composable
internal fun LiveShortFormOverlay(
    overlay: OverlayItem,
    currentOutMs: Long,
    fontFamily: FontFamily? = null,
) {
    val elapsedMs = (currentOutMs - overlay.outStartMs).coerceAtLeast(0L)
    val anim = KeyframeInterpolator.evaluateEntrance(overlay.entranceAnim, elapsedMs)
    val align = when (overlay.position) {
        OverlayPosition.TOP -> Alignment.TopCenter
        OverlayPosition.CENTER -> Alignment.Center
        OverlayPosition.BOTTOM -> Alignment.BottomCenter
        OverlayPosition.TOP_LEFT -> Alignment.TopStart
        OverlayPosition.TOP_RIGHT -> Alignment.TopEnd
        OverlayPosition.BOTTOM_LEFT -> Alignment.BottomStart
        OverlayPosition.BOTTOM_RIGHT -> Alignment.BottomEnd
    }
    val badgeBg = when (overlay.kind) {
        OverlayKind.CALLOUT, OverlayKind.STICKER -> Color(0xE6FFD166)
        else -> Color(0xCC14171F)
    }
    val badgeFg = when (overlay.kind) {
        OverlayKind.CALLOUT, OverlayKind.STICKER -> Color(0xFF14171F)
        else -> Color.White
    }
    val label = overlay.text.ifBlank { overlay.subtitle.orEmpty().ifBlank { overlay.kind.name } }

    val context = LocalContext.current
    val stickerAssetId = overlay.assetId?.takeIf {
        overlay.kind == OverlayKind.STICKER && VideoStickerLibrary.isCatalogSticker(it)
    }
    var stickerBitmap by remember(stickerAssetId) { mutableStateOf<Bitmap?>(null) }
    LaunchedEffect(stickerAssetId) {
        val aid = stickerAssetId ?: return@LaunchedEffect
        val file = VideoStickerLibrary.ensureDownloaded(context, aid) ?: return@LaunchedEffect
        stickerBitmap = withContext(Dispatchers.IO) {
            runCatching { BitmapFactory.decodeFile(file.absolutePath) }.getOrNull()
        }
    }

    if (stickerBitmap != null) {
        Box(modifier = Modifier.fillMaxSize().padding(14.dp)) {
            Image(
                bitmap = stickerBitmap!!.asImageBitmap(),
                contentDescription = overlay.text.ifBlank { "贴纸" },
                contentScale = ContentScale.Fit,
                modifier = Modifier
                    .align(align)
                    .size(96.dp)
                    .graphicsLayer {
                        val s = (overlay.scale * 3.2f * anim.scale).coerceIn(0.35f, 3.0f)
                        scaleX = s
                        scaleY = s
                        rotationZ = overlay.rotationDegrees + anim.rotationDegrees
                        alpha = (overlay.opacity * anim.opacity).coerceIn(0f, 1f)
                        translationY = anim.translateY * 40f
                    },
            )
        }
        return
    }

    Box(modifier = Modifier.fillMaxSize().padding(14.dp)) {
        Column(
            modifier = Modifier
                .align(align)
                .graphicsLayer {
                    val s = (overlay.scale * anim.scale).coerceIn(0.4f, 2.5f)
                    scaleX = s
                    scaleY = s
                    rotationZ = overlay.rotationDegrees + anim.rotationDegrees
                    alpha = (overlay.opacity * anim.opacity).coerceIn(0f, 1f)
                    translationY = anim.translateY * 40f
                }
                .clip(DsSquircleShape(AgclioDesign.radii.sm))
                .background(badgeBg)
                .padding(horizontal = 10.dp, vertical = 5.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium.copy(
                    fontWeight = FontWeight.Bold,
                    fontFamily = fontFamily ?: FontFamily.Default,
                ),
                color = badgeFg,
                textAlign = TextAlign.Center,
            )
            if (!overlay.subtitle.isNullOrBlank() && overlay.text.isNotBlank()) {
                Text(
                    text = overlay.subtitle.orEmpty(),
                    style = MaterialTheme.typography.labelSmall.copy(
                        fontFamily = fontFamily ?: FontFamily.Default,
                    ),
                    color = badgeFg.copy(alpha = 0.82f),
                    textAlign = TextAlign.Center,
                )
            }
        }
    }
}

@Composable
internal fun LiveCaptionOverlay(
    caption: CaptionEvent,
    currentOutMs: Long,
    preset: CaptionPreset,
    captionStyle: CaptionStyleConfig? = null,
    fontFamily: FontFamily? = null,
    bottomPad: Dp,
    modifier: Modifier = Modifier,
) {
    val lines = if (caption.lines.isNotEmpty()) caption.lines else listOf(caption.text)
    val activeWordIdx = remember(caption, currentOutMs) {
        VideoStudioUiLogic.findActiveCaptionWordIndex(caption, currentOutMs)
    }
    val effectiveBg = remember(captionStyle, preset) {
        when {
            captionStyle != null -> captionStyle.background?.takeIf { it.style != CaptionBackgroundStyle.NONE }
            preset == CaptionPreset.BOLD_CARD -> CaptionBackground(
                style = CaptionBackgroundStyle.BLOCK,
                color = "#14171F",
                alpha = 0.88f,
            )
            preset == CaptionPreset.MINIMAL -> CaptionBackground(
                style = CaptionBackgroundStyle.PER_LINE,
                color = "#14171F",
                alpha = 0.54f,
            )
            else -> null
        }
    }
    val useOutline = captionStyle?.outline ?: (preset == CaptionPreset.CLEAN)
    val softFadeMs = (captionStyle?.softFadeMs ?: 0).coerceIn(0, 600)
    val fadeAlpha = CaptionBitmapOverlay.computeSoftFadeAlpha(
        timeMs = currentOutMs,
        startMs = caption.outStartMs,
        endMs = caption.outEndMs,
        fadeMs = softFadeMs,
    )
    val textColor = remember(captionStyle, preset) {
        captionStyle?.textColor?.let { hex ->
            runCatching { Color(android.graphics.Color.parseColor(hex.trim())) }.getOrNull()
        } ?: when (preset) {
            CaptionPreset.BOLD_CARD -> Color(0xFFFFD166)
            else -> Color.White
        }
    }
    val bgTint = remember(effectiveBg) {
        effectiveBg?.let { bg ->
            val base = runCatching { Color(android.graphics.Color.parseColor(bg.color.trim())) }.getOrDefault(Color.Black)
            base.copy(alpha = bg.alpha.coerceIn(0f, 1f))
        }
    }
    val useWordHighlight = captionStyle?.wordHighlight ?: (preset == CaptionPreset.BOLD_CARD)
    val useWordPop = useWordHighlight && (captionStyle?.wordPop == true)
    val highlightColor = remember(captionStyle?.highlightColor) {
        captionStyle?.highlightColor?.let { hex ->
            runCatching { Color(android.graphics.Color.parseColor(hex.trim())) }.getOrNull()
        } ?: Color(0xFFFFD166)
    }
    val containerShape = DsSquircleShape(AgclioDesign.radii.sm)
    val resolvedFontFamily = fontFamily ?: FontFamily.Default
    val outlineColor = remember(captionStyle?.outlineColor) {
        captionStyle?.outlineColor?.let { hex ->
            runCatching { Color(android.graphics.Color.parseColor(hex.trim())) }.getOrNull()
        } ?: Color(0xFF0C0C0E)
    }
    val outlineWeight = (captionStyle?.outlineWidth ?: 0.35f).coerceIn(0f, 1f)
    val textShadow = if (useOutline || effectiveBg == null) {
        Shadow(
            color = (if (useOutline) outlineColor else Color.Black).copy(alpha = if (useOutline) 0.96f else 0.78f),
            offset = Offset(0f, if (useOutline) 0.8f + outlineWeight * 1.4f else 1.5f),
            blurRadius = if (useOutline) 1.6f + outlineWeight * 3.0f else 4f,
        )
    } else {
        null
    }
    val textSize = if (preset == CaptionPreset.BOLD_CARD) 14.sp else 13.sp
    val secondaryTextSize = if (preset == CaptionPreset.BOLD_CARD) 10.5.sp else 10.sp
    val secondaryText = caption.secondaryText?.trim()?.takeIf { it.isNotEmpty() }

    val joinedText = remember(lines) { lines.joinToString("\n") }
    val activeRange = remember(joinedText, caption.words, activeWordIdx, useWordHighlight) {
        if (useWordHighlight && activeWordIdx != null && activeWordIdx >= 0 && caption.words.isNotEmpty()) {
            CaptionBitmapOverlay.findActiveWordRange(joinedText, caption.words, activeWordIdx)
        } else {
            null
        }
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .graphicsLayer { alpha = fadeAlpha }
            .padding(start = 12.dp, end = 12.dp, bottom = bottomPad),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        if (effectiveBg?.style == CaptionBackgroundStyle.PER_LINE && bgTint != null) {
            var lineOffset = 0
            lines.forEach { line ->
                val lineStart = lineOffset
                val lineEnd = lineStart + line.length
                lineOffset = lineEnd + 1
                val localStart = activeRange?.let { maxOf(it.first, lineStart) - lineStart }
                val localEnd = activeRange?.let { minOf(it.last + 1, lineEnd) - lineStart }
                Box(
                    modifier = Modifier
                        .clip(containerShape)
                        .background(bgTint)
                        .padding(horizontal = 9.dp, vertical = 3.dp),
                ) {
                    if (localStart != null && localEnd != null && localStart < localEnd) {
                        val annotatedLine = buildAnnotatedString {
                            if (localStart > 0) append(line.substring(0, localStart))
                            withStyle(
                                SpanStyle(
                                    color = highlightColor,
                                    fontWeight = FontWeight.ExtraBold,
                                    fontSize = if (useWordPop) textSize * CaptionBitmapOverlay.WORD_POP_SCALE else textSize,
                                ),
                            ) {
                                append(line.substring(localStart, localEnd))
                            }
                            if (localEnd < line.length) append(line.substring(localEnd))
                        }
                        Text(
                            text = annotatedLine,
                            color = textColor,
                            textAlign = TextAlign.Center,
                            style = MaterialTheme.typography.bodySmall.copy(
                                fontSize = textSize,
                                fontWeight = FontWeight.Bold,
                                fontFamily = resolvedFontFamily,
                                shadow = textShadow,
                            ),
                        )
                    } else {
                        Text(
                            text = line,
                            color = textColor,
                            textAlign = TextAlign.Center,
                            style = MaterialTheme.typography.bodySmall.copy(
                                fontSize = textSize,
                                fontWeight = FontWeight.Bold,
                                fontFamily = resolvedFontFamily,
                                shadow = textShadow,
                            ),
                        )
                    }
                }
            }
            if (secondaryText != null) {
                Box(
                    modifier = Modifier
                        .clip(containerShape)
                        .background(bgTint)
                        .padding(horizontal = 8.dp, vertical = 2.dp),
                ) {
                    Text(
                        text = secondaryText,
                        color = textColor.copy(alpha = 0.88f),
                        textAlign = TextAlign.Center,
                        style = MaterialTheme.typography.bodySmall.copy(
                            fontSize = secondaryTextSize,
                            fontWeight = FontWeight.Medium,
                            fontFamily = resolvedFontFamily,
                            shadow = textShadow,
                        ),
                    )
                }
            }
        } else {
            val containerModifier = when {
                effectiveBg?.style == CaptionBackgroundStyle.GRADIENT_FADE && bgTint != null -> Modifier
                    .clip(containerShape)
                    .background(
                        Brush.horizontalGradient(
                            0f to Color.Transparent,
                            0.18f to bgTint,
                            0.82f to bgTint,
                            1f to Color.Transparent,
                        ),
                    )
                    .padding(horizontal = 22.dp, vertical = 4.dp)
                effectiveBg?.style == CaptionBackgroundStyle.BLOCK && bgTint != null -> Modifier
                    .clip(containerShape)
                    .background(bgTint)
                    .padding(horizontal = 10.dp, vertical = 4.dp)
                else -> Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
            }
            Column(
                modifier = containerModifier,
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                if (activeRange != null) {
                    val annotated = buildAnnotatedString {
                        if (activeRange.first > 0) {
                            append(joinedText.substring(0, activeRange.first))
                        }
                        withStyle(
                            SpanStyle(
                                color = highlightColor,
                                fontWeight = FontWeight.ExtraBold,
                                fontSize = if (useWordPop) textSize * CaptionBitmapOverlay.WORD_POP_SCALE else textSize,
                            ),
                        ) {
                            append(joinedText.substring(activeRange.first, activeRange.last + 1))
                        }
                        if (activeRange.last + 1 < joinedText.length) {
                            append(joinedText.substring(activeRange.last + 1))
                        }
                    }
                    Text(
                        text = annotated,
                        color = textColor,
                        textAlign = TextAlign.Center,
                        style = MaterialTheme.typography.bodySmall.copy(
                            fontSize = textSize,
                            fontWeight = FontWeight.Bold,
                            fontFamily = resolvedFontFamily,
                            shadow = textShadow,
                        ),
                    )
                } else {
                    lines.forEach { line ->
                        Text(
                            text = line,
                            color = textColor,
                            textAlign = TextAlign.Center,
                            style = MaterialTheme.typography.bodySmall.copy(
                                fontSize = textSize,
                                fontWeight = FontWeight.Bold,
                                fontFamily = resolvedFontFamily,
                                shadow = textShadow,
                            ),
                        )
                    }
                }
                if (secondaryText != null) {
                    Text(
                        text = secondaryText,
                        color = textColor.copy(alpha = 0.88f),
                        textAlign = TextAlign.Center,
                        modifier = Modifier.padding(top = 2.dp),
                        style = MaterialTheme.typography.bodySmall.copy(
                            fontSize = secondaryTextSize,
                            fontWeight = FontWeight.Medium,
                            fontFamily = resolvedFontFamily,
                            shadow = textShadow,
                        ),
                    )
                }
            }
        }
    }
}
