package com.agclio.ui.video

import com.agclio.core.resources.R
import androidx.compose.ui.res.stringResource
import android.net.Uri
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.agclio.core.video.EditPlan
import com.agclio.theme.AgclioDesign
import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.ui.designsystem.dsMaterialBackdrop

/** This gesture stays mounted when the GPU and original-clip players exchange places. */
@Composable
internal fun VideoPreviewStage(
    sourceUri: Uri,
    plan: EditPlan,
    currentSourceMs: Long,
    currentOutputMs: Long,
    isPlaying: Boolean,
    isVisible: Boolean,
    isComparingOriginal: Boolean,
    showSafeZone: Boolean,
    seekRequestMs: VideoSeekRequest?,
    onSeekConsumed: () -> Unit,
    onComparingChanged: (Boolean) -> Unit,
    onPlaybackTick: (sourceMs: Long, outputMs: Long, isPlaying: Boolean) -> Unit,
    previewEngine: PreviewRenderEngine = PreviewRenderEngine.COMPOSITION_WYSIWYG,
    onFallbackToCompat: (String) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val haptic = LocalHapticFeedback.current
    val onCompare by rememberUpdatedState(onComparingChanged)
    Box(modifier = modifier.fillMaxWidth()) {
        VideoPreviewContent(
            sourceUri = sourceUri,
            plan = plan,
            currentSourceMs = currentSourceMs,
            currentOutputMs = currentOutputMs,
            isPlaying = isPlaying,
            isVisible = isVisible,
            isComparingOriginal = isComparingOriginal,
            showSafeZone = showSafeZone,
            seekRequestMs = seekRequestMs,
            onSeekConsumed = onSeekConsumed,
            onPlaybackTick = onPlaybackTick,
            previewEngine = previewEngine,
            onFallbackToCompat = onFallbackToCompat,
            modifier = Modifier.fillMaxSize(),
        )
        // Top-right hold-to-compare pill (press & hold to view raw uncut footage)
        Row(
            modifier = Modifier
                .align(Alignment.TopEnd)
                .padding(AgclioDesign.spacing.md)
                .dsMaterialBackdrop(
                    shape = CircleShape,
                    base = if (isComparingOriginal) {
                        MaterialTheme.colorScheme.primary.copy(alpha = 0.88f)
                    } else {
                        Color.Black.copy(alpha = 0.52f)
                    },
                )
                .pointerInput(Unit) {
                    detectTapGestures(
                        onPress = {
                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                            onCompare(true)
                            try {
                                tryAwaitRelease()
                            } finally {
                                onCompare(false)
                            }
                        },
                    )
                }
                .padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Icon(
                imageVector = if (isComparingOriginal) DsRoundedIcons.Eye else DsRoundedIcons.EyeOff,
                contentDescription = null,
                tint = Color.White,
                modifier = Modifier.size(14.dp),
            )
            Text(
                text = stringResource(R.string.video_preview_hold_compare_original),
                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Medium),
                color = Color.White,
            )
        }
    }
}
