package com.agclio.ui.video

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.agclio.core.video.KeyframeInterpolator
import com.agclio.core.video.OverlayItem
import com.agclio.core.video.OverlayKind
import com.agclio.core.video.OverlayPosition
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
